package com.officemanipulator.config;

import org.apache.poi.openxml4j.util.ZipSecureFile;

/**
 * POI refuses an Office file as a "zip bomb" when a part compresses better than 100:1. Ordinary EMF
 * drawings do (seen: 849748 → 8491 bytes), so such presentations could be neither uploaded nor saved.
 * The ratio is relaxed and, in exchange, each part's size is capped (POI's default is 4 GB).
 */
public final class ZipLimits {
    static final double MIN_INFLATE_RATIO = 0.001;
    static final long MAX_PART_BYTES = 256L * 1024 * 1024;

    private ZipLimits() {}

    /** POI keeps these globally; call once before any document is opened. */
    public static void apply() {
        ZipSecureFile.setMinInflateRatio(MIN_INFLATE_RATIO);
        ZipSecureFile.setMaxEntrySize(MAX_PART_BYTES);
    }
}
