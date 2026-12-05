package net.rasanovum.roxy.legacy.bridge;

import java.lang.reflect.Field;
import java.util.function.IntPredicate;

import net.minecraft.block.Block;

/** AE2's canRenderInPass initializes its thread-local helper, even when it declines the pass. */
final class CableRenderPasses {

    private CableRenderPasses() {}

    private static final class Helper {

        static final ThreadLocal<?> INSTANCES = instances();

        private static ThreadLocal<?> instances() {
            try {
                return (ThreadLocal<?>) Class.forName("appeng.client.render.BusRenderHelper")
                    .getField("instances")
                    .get(null);
            } catch (ReflectiveOperationException missing) {
                throw new IllegalStateException("Cannot access the AE2 cable renderer", missing);
            }
        }
    }

    private static final class Fields {

        final Field current, requested, items;

        Fields(Class<?> type) throws NoSuchFieldException {
            current = field(type, "currentPass");
            requested = field(type, "renderingForPass");
            items = field(type, "itemsRendered");
        }

        private static Field field(Class<?> type, String name) throws NoSuchFieldException {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        }
    }

    private static final ClassValue<Fields> FIELDS = new ClassValue<Fields>() {

        @Override
        protected Fields computeValue(Class<?> type) {
            try {
                return new Fields(type);
            } catch (NoSuchFieldException missing) {
                throw new IllegalStateException("Cannot preserve the AE2 cable render pass", missing);
            }
        }
    };

    static void render(Block block, Runnable draw) throws IllegalAccessException {
        render(Helper.INSTANCES.get(), block::canRenderInPass, draw);
    }

    static void render(Object helper, IntPredicate select, Runnable draw) throws IllegalAccessException {
        Fields fields = FIELDS.get(helper.getClass());
        int current = fields.current.getInt(helper);
        int requested = fields.requested.getInt(helper);
        int items = fields.items.getInt(helper);
        try {
            for (int pass = 0; pass <= 1; pass++) {
                if (select.test(pass)) draw.run();
            }
        } finally {
            fields.current.setInt(helper, current);
            fields.requested.setInt(helper, requested);
            fields.items.setInt(helper, items);
        }
    }
}
