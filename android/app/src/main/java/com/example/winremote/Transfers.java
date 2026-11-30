package com.example.winremote;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Recent file transfers (both directions), shown on the Data activity screen. */
public final class Transfers {
    public static final class Tx {
        public final String name;
        public final boolean toPc;            // true = phone -> PC, false = PC -> phone
        public final long total, start = System.currentTimeMillis();
        public volatile long done, end;
        public volatile boolean failed;
        public volatile double speed;         // bytes per second, updated about once a second
        private long wT = System.nanoTime(), wDone;

        Tx(String name, boolean toPc, long total) { this.name = name; this.toPc = toPc; this.total = total; }

        public void add(long n) { set(done + n); }

        public synchronized void set(long absolute) {
            done = absolute;
            long now = System.nanoTime();
            if (now - wT >= 1_000_000_000L) { speed = (done - wDone) / ((now - wT) / 1e9); wT = now; wDone = done; }
        }

        public synchronized void finish() { if (end == 0) { end = System.currentTimeMillis(); failed = total > 0 && done < total; speed = 0; } }
        public synchronized void fail() { if (end == 0) { end = System.currentTimeMillis(); failed = true; speed = 0; } }
        public boolean active() { return end == 0; }
    }

    private static final List<Tx> LIST = new CopyOnWriteArrayList<>();

    public static Tx begin(String name, boolean toPc, long total) {
        Tx t = new Tx(name, toPc, total);
        LIST.add(0, t);
        while (LIST.size() > 15) LIST.remove(LIST.size() - 1);
        return t;
    }

    public static List<Tx> all() { return LIST; }
}
