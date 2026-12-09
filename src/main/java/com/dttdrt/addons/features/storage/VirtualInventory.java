package com.dttdrt.addons.features.storage;

import com.mojang.serialization.DataResult;
import net.minecraft.client.Minecraft;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.item.ItemStack;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Cached inventory contents of a single Ender Chest or Backpack page.
 * Serializes item stacks to Base64-compressed NBT via ItemStack.OPTIONAL_CODEC.
 */
public final class VirtualInventory {

    private static final String INVENTORY_KEY = "INVENTORY";
    private final int rows;
    private final Object decodeLock = new Object();
    private volatile List<ItemStack> decodedStacks;
    private volatile RegistryAccess decodedWithAccess;
    private volatile String persistedBase64;
    private final CompletableFuture<String> serializedBase64Future;

    public VirtualInventory(List<ItemStack> stacks) {
        List<ItemStack> copy;
        if (stacks == null) {
            copy = List.of();
        } else {
            List<ItemStack> tmp = new ArrayList<>(stacks.size());
            for (ItemStack s : stacks) {
                tmp.add(s == null ? ItemStack.EMPTY : s.copy());
            }
            copy = Collections.unmodifiableList(tmp);
        }
        this.decodedStacks = copy;
        this.rows = copy.size() / 9;

        Minecraft mc = Minecraft.getInstance();
        RegistryAccess liveAccess = (mc != null && mc.level != null) ? mc.level.registryAccess() : null;
        this.decodedWithAccess = liveAccess;
        this.persistedBase64 = "";
        this.serializedBase64Future = CompletableFuture.supplyAsync(() -> {
            String encoded = encodeToBase64(copy, liveAccess);
            if (!encoded.isEmpty()) {
                this.persistedBase64 = encoded;
            }
            return encoded;
        });
    }

    private VirtualInventory(String persistedBase64, int rows) {
        this.persistedBase64 = persistedBase64;
        this.rows = rows;
        this.decodedStacks = null;
        this.decodedWithAccess = null;
        this.serializedBase64Future = CompletableFuture.completedFuture(persistedBase64);
    }

    public List<ItemStack> stacks() {
        Minecraft mc = Minecraft.getInstance();
        RegistryAccess liveAccess = (mc != null && mc.level != null) ? mc.level.registryAccess() : null;

        List<ItemStack> current = this.decodedStacks;
        if (current != null) {
            String b64 = this.persistedBase64;
            if (liveAccess != null && this.decodedWithAccess != liveAccess && b64 != null && !b64.isEmpty()) {
                synchronized (decodeLock) {
                    if (this.decodedWithAccess != liveAccess) {
                        List<ItemStack> redecoded = decodeFromBase64(b64, liveAccess);
                        if (redecoded != null) {
                            this.decodedStacks = redecoded;
                            this.decodedWithAccess = liveAccess;
                            return redecoded;
                        }
                    }
                }
            }
            return this.decodedStacks;
        }

        if (liveAccess != null) {
            synchronized (decodeLock) {
                if (this.decodedStacks == null) {
                    List<ItemStack> decoded = decodeFromBase64(this.persistedBase64, liveAccess);
                    if (decoded != null) {
                        this.decodedStacks = decoded;
                        this.decodedWithAccess = liveAccess;
                        return decoded;
                    }
                } else {
                    return this.decodedStacks;
                }
            }
        }

        int slotCount = Math.max(0, rows * 9);
        return Collections.nCopies(slotCount, ItemStack.EMPTY);
    }

    public int rows() {
        return rows;
    }

    public CompletableFuture<String> getSerializedFuture() {
        return serializedBase64Future;
    }

    public String serializeBlocking() {
        String cached = this.persistedBase64;
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }
        try {
            String result = serializedBase64Future.get();
            if (result != null && !result.isEmpty()) {
                this.persistedBase64 = result;
                return result;
            }
        } catch (Exception ignored) {
        }
        List<ItemStack> current = this.decodedStacks;
        if (current != null) {
            String encoded = encodeToBase64(current, this.decodedWithAccess);
            if (!encoded.isEmpty()) {
                this.persistedBase64 = encoded;
            }
            return encoded;
        }
        return "";
    }

    private static RegistryOps<Tag> createOps(RegistryAccess preferredAccess) {
        RegistryAccess access = preferredAccess;
        if (access == null) {
            Minecraft mc = Minecraft.getInstance();
            access = (mc != null && mc.level != null)
                    ? mc.level.registryAccess()
                    : RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        return access.createSerializationContext(NbtOps.INSTANCE);
    }

    private static String encodeToBase64(List<ItemStack> items, RegistryAccess capturedAccess) {
        try {
            RegistryOps<Tag> ops = createOps(capturedAccess);
            ListTag list = new ListTag();
            for (ItemStack stack : items) {
                ItemStack safe = stack != null ? stack : ItemStack.EMPTY;
                try {
                    DataResult<Tag> res = ItemStack.OPTIONAL_CODEC.encodeStart(ops, safe);
                    list.add(res.result().orElseGet(CompoundTag::new));
                } catch (Exception ignored) {
                    list.add(new CompoundTag());
                }
            }
            CompoundTag root = new CompoundTag();
            root.put(INVENTORY_KEY, list);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            NbtIo.writeCompressed(root, baos);
            return Base64.getEncoder().encodeToString(baos.toByteArray());
        } catch (Exception e) {
            return "";
        }
    }

    private static List<ItemStack> decodeFromBase64(String base64, RegistryAccess access) {
        if (base64 == null || base64.isEmpty()) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(base64);
            CompoundTag root = NbtIo.readCompressed(
                    new ByteArrayInputStream(raw), NbtAccounter.create(100_000_000L));
            Optional<ListTag> opt = root.getList(INVENTORY_KEY);
            if (opt.isEmpty()) {
                return null;
            }
            ListTag list = opt.get();
            RegistryOps<Tag> ops = createOps(access);
            List<ItemStack> stacks = new ArrayList<>(list.size());
            for (Tag tag : list) {
                try {
                    ItemStack decoded = ItemStack.OPTIONAL_CODEC.parse(ops, tag)
                            .result()
                            .orElse(ItemStack.EMPTY);
                    stacks.add(decoded);
                } catch (Exception ignored) {
                    stacks.add(ItemStack.EMPTY);
                }
            }
            if (stacks.isEmpty() || stacks.size() % 9 != 0) {
                return null;
            }
            return Collections.unmodifiableList(stacks);
        } catch (Exception e) {
            return null;
        }
    }

    public static VirtualInventory fromPersistedBase64(String base64) {
        if (base64 == null || base64.isEmpty()) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(base64);
            CompoundTag root = NbtIo.readCompressed(
                    new ByteArrayInputStream(raw), NbtAccounter.create(100_000_000L));
            Optional<ListTag> opt = root.getList(INVENTORY_KEY);
            if (opt.isEmpty()) {
                return null;
            }
            int size = opt.get().size();
            if (size <= 0 || size % 9 != 0) {
                return null;
            }
            return new VirtualInventory(base64, size / 9);
        } catch (Exception e) {
            return null;
        }
    }

    public static VirtualInventory deserialize(String base64) {
        return fromPersistedBase64(base64);
    }
}
