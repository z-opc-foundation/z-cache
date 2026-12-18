package com.zifang.z.cache.common.cluster;

import java.nio.charset.StandardCharsets;

/**
 * Redis Cluster 槽位计算：CRC16-XMODEM 取低 14 位，支持 {hash tag}。
 */
public final class ClusterHash {

    public static final int SLOT_COUNT = 16384;

    private static final int[] CRC16_TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int crc = i << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = ((crc & 0x8000) != 0) ? ((crc << 1) ^ 0x1021) : (crc << 1);
                crc &= 0xFFFF;
            }
            CRC16_TABLE[i] = crc;
        }
    }

    private ClusterHash() {
    }

    public static int slot(byte[] key) {
        return crc16(key) & (SLOT_COUNT - 1);
    }

    public static int slot(String key) {
        if (key == null) {
            key = "";
        }
        String hashed = key;
        int start = key.indexOf('{');
        if (start >= 0) {
            int end = key.indexOf('}', start + 1);
            if (end > start + 1) {
                hashed = key.substring(start + 1, end);
            }
        }
        return slot(hashed.getBytes(StandardCharsets.UTF_8));
    }

    public static int crc16(byte[] data) {
        int crc = 0;
        if (data == null) {
            return crc;
        }
        for (byte b : data) {
            crc = ((crc << 8) ^ CRC16_TABLE[((crc >>> 8) ^ (b & 0xFF)) & 0xFF]) & 0xFFFF;
        }
        return crc;
    }
}
