package net.rasanovum.roxy.legacy.terrain;

/** A section can span several render frames. Its previous submission stays immutable for Voxy's worker. */
final class SectionCapture {

    static final class Region {

        final int minX, minY, minZ, maxX, maxY, maxZ;

        Region(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            this.minX = Math.max(0, minX);
            this.minY = Math.max(0, minY);
            this.minZ = Math.max(0, minZ);
            this.maxX = Math.min(15, maxX);
            this.maxY = Math.min(15, maxY);
            this.maxZ = Math.min(15, maxZ);
        }

        Region union(Region other) {
            if (minX <= other.minX && minY <= other.minY
                && minZ <= other.minZ
                && maxX >= other.maxX
                && maxY >= other.maxY
                && maxZ >= other.maxZ) return this;
            return new Region(
                Math.min(minX, other.minX),
                Math.min(minY, other.minY),
                Math.min(minZ, other.minZ),
                Math.max(maxX, other.maxX),
                Math.max(maxY, other.maxY),
                Math.max(maxZ, other.maxZ));
        }
    }

    static final Region FULL = new Region(0, 0, 0, 15, 15, 15);
    final Region region;
    private final long[] previous;
    private long[] output;
    int x, z;

    SectionCapture(Region region, long[] previous) {
        this.previous = previous;
        this.region = previous == null || region == null ? FULL : region;
        x = this.region.minX;
        z = this.region.minZ;
        if (previous == null) output = new long[4096];
    }

    void put(int index, long voxel) {
        if (output == null) {
            if (previous[index] == voxel) return;
            output = previous.clone();
        }
        output[index] = voxel;
    }

    boolean advanceColumn() {
        if (++x > region.maxX) {
            x = region.minX;
            z++;
        }
        return z <= region.maxZ;
    }

    /** Null means that every sampled voxel matched the last submission. */
    long[] changedData() {
        return output;
    }
}
