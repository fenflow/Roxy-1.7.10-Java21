package net.rasanovum.roxy.legacy.modern;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Collection;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.rendering.ChunkBoundRenderer;

/** Supplies Voxy's near-terrain occlusion boxes from sections Angelica has actually built. */
public final class AngelicaSections {

    private final Method instance;
    private final Method manager;
    private final Method sections;
    private final MethodHandle built, position;
    private LongOpenHashSet previous = new LongOpenHashSet();
    private LongOpenHashSet next = new LongOpenHashSet();

    public AngelicaSections() throws ReflectiveOperationException {
        Class<?> renderer = Class.forName("com.gtnewhorizons.angelica.rendering.celeritas.CeleritasWorldRenderer");
        Class<?> managerType = Class.forName("org.embeddedt.embeddium.impl.render.chunk.RenderSectionManager");
        Class<?> section = Class.forName("org.embeddedt.embeddium.impl.render.chunk.RenderSection");
        instance = renderer.getMethod("getInstanceOrNull");
        manager = renderer.getMethod("getRenderSectionManager");
        sections = managerType.getMethod("getAllRenderSections");
        // Both hosts pack X/Z/Y into the same 22/22/20-bit layout. Primitive handles avoid boxing
        // each coordinate and creating reflection argument arrays for every section in every frame.
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        built = lookup.findVirtual(section, "isBuilt", MethodType.methodType(boolean.class))
            .asType(MethodType.methodType(boolean.class, Object.class));
        position = lookup.findVirtual(section, "positionAsLong", MethodType.methodType(long.class))
            .asType(MethodType.methodType(long.class, Object.class));
    }

    public void sync(ChunkBoundRenderer bounds) throws ReflectiveOperationException {
        next.clear();
        Object renderer = instance.invoke(null);
        Object sectionManager = renderer == null ? null : manager.invoke(renderer);
        if (sectionManager != null) {
            Collection<?> active = (Collection<?>) sections.invoke(sectionManager);
            try {
                for (Object section : active) {
                    if ((boolean) built.invokeExact(section)) next.add((long) position.invokeExact(section));
                }
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Throwable failure) {
                throw new ReflectiveOperationException(failure);
            }
        }
        for (LongIterator it = previous.iterator(); it.hasNext();) {
            long pos = it.nextLong();
            if (!next.contains(pos)) bounds.removeSection(pos);
        }
        for (LongIterator it = next.iterator(); it.hasNext();) {
            long pos = it.nextLong();
            if (!previous.contains(pos)) bounds.addSection(pos);
        }
        LongOpenHashSet spare = previous;
        previous = next;
        next = spare;
    }

    public int count() {
        return previous.size();
    }
}
