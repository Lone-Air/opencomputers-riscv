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
    public static final String WINDOWS_X86_64_RESOURCE = "/assets/ocriscv/natives/windows-x86_64/ocriscv_native.dll";

    private static final String FALLBACK_INFO = "pure-java fallback";
    private static final int COPY_BUFFER_SIZE = 8192;

    private static volatile boolean attempted;
    private static volatile boolean loaded;
    private static volatile String loadedLibraryInfo = FALLBACK_INFO;
    private static volatile String lastError;

    private NativeLoader() {}

    /**
     * Attempts to extract and load the native JNI library for the current OS and CPU architecture.
     *
     * <p>
     * The load attempt is cached so it only runs once per JVM lifetime. This method never throws;
     * on any error or unsupported platform it logs cleanly and returns {@code false}.
     */
    public static synchronized boolean tryLoad() {
        if (attempted) {
            return loaded;
        }
        attempted = true;

        String osName = System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT);
        String osArch = System.getProperty("os.arch", "")
            .toLowerCase(Locale.ROOT);

        boolean isX8664 = "amd64".equals(osArch) || "x86_64".equals(osArch) || "x64".equals(osArch);
        String platformLabel;
        String resourcePath;
        String suffix;

        if (isX8664 && osName.contains("linux")) {
            platformLabel = "linux-x86_64";
            resourcePath = LINUX_X86_64_RESOURCE;
            suffix = ".so";
        } else if (isX8664 && osName.contains("win")) {
            platformLabel = "windows-x86_64";
            resourcePath = WINDOWS_X86_64_RESOURCE;
            suffix = ".dll";
        } else {
            loaded = false;
            loadedLibraryInfo = FALLBACK_INFO;
            lastError = "unsupported platform (" + osName + " / " + osArch + ")";
            OcRiscVMod.LOG
                .info("No native RV64GC JNI binary for platform ({} / {}); using pure-Java fallback", osName, osArch);
            return false;
        }

        File tempLib = null;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            in = NativeLoader.class.getResourceAsStream(resourcePath);
            if (in == null) {
                loaded = false;
                loadedLibraryInfo = FALLBACK_INFO;
                lastError = "native resource missing (" + resourcePath + ")";
                OcRiscVMod.LOG
                    .warn("Native RV64GC JNI library resource not found ({}); using pure-Java fallback", resourcePath);
                return false;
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
            loaded = true;
            loadedLibraryInfo = platformLabel + " (JNI)";
            lastError = null;
            OcRiscVMod.LOG.info("Loaded native RV64GC JNI accelerator: {}", loadedLibraryInfo);
            return true;
        } catch (Throwable t) {
            loaded = false;
            loadedLibraryInfo = FALLBACK_INFO;
            lastError = t.toString();
            OcRiscVMod.LOG.warn(
                "Failed to load native RV64GC JNI library ({}); using pure-Java fallback: {}",
                resourcePath,
                t.toString());
            if (tempLib != null) {
                tempLib.delete();
            }
            return false;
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
        if (!attempted) {
            return tryLoad();
        }
        return loaded;
    }

    /**
     * Returns a human-readable description of the active execution backend
     * (for example, {@code "linux-x86_64 (JNI)"}, {@code "windows-x86_64 (JNI)"}, or {@code "pure-java fallback"}).
     */
    public static String getLoadedLibraryInfo() {
        return loadedLibraryInfo;
    }

    /**
     * Returns the error reason recorded during the last failed {@link #tryLoad()} attempt,
     * or {@code null} if loading succeeded or has not yet been attempted.
     */
    public static String getLastError() {
        return lastError;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {}
        }
    }
}
