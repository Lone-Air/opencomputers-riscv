package com.ocriscv.cpu;

import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

import com.ocriscv.OcRiscVMod;

/**
 * Loads the platform-specific native RV64GC JNI accelerator library from mod JAR resources,
 * falling back cleanly to the pure-Java interpreter when unavailable.
 */
public final class NativeLoader {

    public static final String LINUX_X86_64_RESOURCE = "/assets/ocriscv/natives/linux-x86_64/libocriscv_native.so";
    public static final String LINUX_AARCH64_RESOURCE = "/assets/ocriscv/natives/linux-aarch64/libocriscv_native.so";
    public static final String WINDOWS_X86_64_RESOURCE = "/assets/ocriscv/natives/windows-x86_64/ocriscv_native.dll";

    private static final String FALLBACK_INFO = "pure-java fallback";
    private static final int COPY_BUFFER_SIZE = 8192;

    /**
     * Thread-safe one-shot native loader state machine.
     *
     * <p>
     * Package-private so concurrency unit tests can deterministically exercise concurrent
     * {@link #isAvailable()} callers racing an in-flight {@link #tryLoad()} without mutating
     * the global JVM native-library state.
     */
    static final class LoaderState {

        interface LoadAction {

            /**
             * Attempts to load the native library, returning the human-readable platform label
             * on success or throwing on failure. Returning {@code null} indicates an unsupported
             * platform without an exception.
             */
            String load() throws Throwable;
        }

        private volatile boolean attempted;
        private volatile boolean loaded;
        private volatile String loadedLibraryInfo = FALLBACK_INFO;
        private volatile String lastError;

        synchronized boolean tryLoad(LoadAction action) {
            if (attempted) {
                return loaded;
            }
            boolean ok = false;
            String info = FALLBACK_INFO;
            String err = null;
            try {
                String label = action.load();
                if (label != null) {
                    ok = true;
                    info = label;
                    err = null;
                } else {
                    ok = false;
                    info = FALLBACK_INFO;
                    err = lastError != null ? lastError : "unavailable";
                }
            } catch (Throwable t) {
                ok = false;
                info = FALLBACK_INFO;
                err = t.toString();
            } finally {
                // Publish outcome fields strictly BEFORE setting volatile attempted = true so any
                // lock-free reader observing attempted == true is guaranteed to see the final state.
                this.loaded = ok;
                this.loadedLibraryInfo = info;
                this.lastError = err;
                this.attempted = true;
            }
            return ok;
        }

        void setFailureDetail(String detail) {
            this.lastError = detail;
        }

        boolean isAvailable(LoadAction action) {
            if (!attempted) {
                return tryLoad(action);
            }
            return loaded;
        }

        String getLoadedLibraryInfo() {
            return loadedLibraryInfo;
        }

        String getLastError() {
            return lastError;
        }
    }

    private static final LoaderState STATE = new LoaderState();

    private static final LoaderState.LoadAction DEFAULT_LOAD_ACTION = new LoaderState.LoadAction() {

        @Override
        public String load() {
            return loadDefaultNativeLibrary();
        }
    };

    private NativeLoader() {}

    /**
     * Attempts to extract and load the native JNI library for the current OS and CPU architecture.
     *
     * <p>
     * The load attempt is cached so it only runs once per JVM lifetime. This method never throws;
     * on any error or unsupported platform it logs cleanly and returns {@code false}.
     */
    public static boolean tryLoad() {
        return STATE.tryLoad(DEFAULT_LOAD_ACTION);
    }

    private static String loadDefaultNativeLibrary() {
        String osName = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT);
        String osArch = System.getProperty("os.arch", "")
            .toLowerCase(Locale.ROOT);

        boolean isX8664 = "amd64".equals(osArch) || "x86_64".equals(osArch) || "x64".equals(osArch);
        String platformLabel;
        String resourcePath;
        String suffix;

        boolean isArm64 = "aarch64".equals(osArch) || "arm64".equals(osArch);
        if (isArm64 && osName.contains("linux")) {
            platformLabel = "linux-aarch64";
            resourcePath = LINUX_AARCH64_RESOURCE;
            suffix = ".so";
        } else if (isX8664 && osName.contains("linux")) {
            platformLabel = "linux-x86_64";
            resourcePath = LINUX_X86_64_RESOURCE;
            suffix = ".so";
        } else if (isX8664 && osName.contains("win")) {
            platformLabel = "windows-x86_64";
            resourcePath = WINDOWS_X86_64_RESOURCE;
            suffix = ".dll";
        } else {
            STATE.setFailureDetail("unsupported platform (" + osName + " / " + osArch + ")");
            OcRiscVMod.LOG
                .info("No native RV64GC JNI binary for platform ({} / {}); using pure-Java fallback", osName, osArch);
            return null;
        }

        File tempLib = null;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = NativeLoader.class.getResourceAsStream(resourcePath);
            if (in == null) {
                STATE.setFailureDetail("native resource missing (" + resourcePath + ")");
                OcRiscVMod.LOG
                    .warn("Native RV64GC JNI library resource not found ({}); using pure-Java fallback", resourcePath);
                return null;
            }

            tempLib = File.createTempFile("ocriscv_native_", suffix);
            tempLib.deleteOnExit();

            out = new FileOutputStream(tempLib);
            byte[] buffer = new byte[COPY_BUFFER_SIZE];
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    out.write(buffer, 0, read);
                }
            }
            out.flush();
            out.close();
            out = null;
            in.close();
            in = null;

            System.load(tempLib.getAbsolutePath());
            String info = platformLabel + " (JNI)";
            OcRiscVMod.LOG.info("Loaded native RV64GC JNI accelerator: {}", info);
            return info;
        } catch (Throwable t) {
            STATE.setFailureDetail(t.toString());
            OcRiscVMod.LOG.warn(
                "Failed to load native RV64GC JNI library ({}); using pure-Java fallback: {}",
                resourcePath,
                t.toString());
            if (tempLib != null) {
                tempLib.delete();
            }
            return null;
        } finally {
            closeQuietly(out);
            closeQuietly(in);
        }
    }

    /**
     * Returns {@code true} if the native RV64GC JNI library is loaded and ready to use,
     * triggering {@link #tryLoad()} if loading has not yet been attempted.
     */
    public static boolean isAvailable() {
        return STATE.isAvailable(DEFAULT_LOAD_ACTION);
    }

    /**
     * Returns a human-readable description of the active execution backend
     * (for example, {@code "linux-x86_64 (JNI)"}, {@code "linux-aarch64 (JNI)"}, {@code "windows-x86_64 (JNI)"}, or {@code "pure-java fallback"}).
     */
    public static String getLoadedLibraryInfo() {
        return STATE.getLoadedLibraryInfo();
    }

    /**
     * Returns the error reason recorded during the last failed {@link #tryLoad()} attempt,
     * or {@code null} if loading succeeded or has not yet been attempted.
     */
    public static String getLastError() {
        return STATE.getLastError();
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {}
        }
    }
}
