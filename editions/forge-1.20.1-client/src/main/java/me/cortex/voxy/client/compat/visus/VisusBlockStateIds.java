package me.cortex.voxy.client.compat.visus;

import dev.visus.api.lod.PipelineView;
import it.unimi.dsi.fastutil.objects.AbstractObject2IntMap;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectSets;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The pack's block.properties ids as the model factory reads them (containsKey, then getInt), answered by the Visus API.
 * Only those two lookups exist: the factory never enumerates.
 */
final class VisusBlockStateIds extends AbstractObject2IntMap<BlockState> {
    private final PipelineView view;

    VisusBlockStateIds(PipelineView view) {
        this.view = view;
    }

    @Override
    public int getInt(Object key) {
        int id = this.view.blockStateId(key);
        return id < 0 ? this.defRetValue : id;
    }

    @Override
    public boolean containsKey(Object key) {
        return this.view.blockStateId(key) >= 0;
    }

    @Override
    public int size() {
        return 0;
    }

    @Override
    public ObjectSet<Entry<BlockState>> object2IntEntrySet() {
        return ObjectSets.emptySet();
    }
}
