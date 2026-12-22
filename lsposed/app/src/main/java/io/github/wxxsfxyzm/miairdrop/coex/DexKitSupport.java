package io.github.wxxsfxyzm.miairdrop.coex;

import org.luckypray.dexkit.DexKitBridge;

/** Small DexKit helper shared by the receivers. */
final class DexKitSupport {
    private static boolean libraryLoaded;

    private DexKitSupport() {}

    static DexKitBridge open(String apkPath) {
        try {
            return DexKitBridge.create(apkPath);
        } catch (UnsatisfiedLinkError missing) {
            synchronized (DexKitSupport.class) {
                if (!libraryLoaded) {
                    System.loadLibrary("dexkit");
                    libraryLoaded = true;
                }
            }
            return DexKitBridge.create(apkPath);
        }
    }

    static <T> T unique(Iterable<T> results, String role) {
        T match = null;
        int count = 0;
        for (T result : results) {
            match = result;
            count++;
        }
        if (count != 1) throw new IllegalStateException(role + " matches=" + count);
        return match;
    }
}
