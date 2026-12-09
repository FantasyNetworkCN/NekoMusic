package com.neko.music.service;

import java.util.Arrays;

/** 可追加的紧凑 int 列表，供 32 位和声 posting 构建使用。 */
final class IntList {
    private int[] values;
    private int size;

    IntList(int[] initial) {
        if (initial == null || initial.length == 0) {
            values = new int[16];
        } else {
            values = Arrays.copyOf(initial, Math.max(16, initial.length + 4));
            size = initial.length;
        }
    }

    void add(int value) {
        if (size == values.length) {
            values = Arrays.copyOf(values, values.length * 2);
        }
        values[size++] = value;
    }

    int[] toArray() {
        return Arrays.copyOf(values, size);
    }
}
