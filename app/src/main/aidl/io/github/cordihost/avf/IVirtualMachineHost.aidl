package io.github.cordihost.avf;

import android.os.ParcelFileDescriptor;
import android.view.Surface;

// No shell command, path, executable, VM configuration or arbitrary file argument.
interface IVirtualMachineHost {
    void destroy() = 16777114;
    String probe() = 1;
    void start(String instance, int memoryMiB, int diskGiB, int cpuCount, boolean internet, in ParcelFileDescriptor console) = 2;
    void stop() = 3;
    int diskCapacity(String instance) = 4;
    void deleteDisk(String instance) = 5;
    int fixedCpuLimit() = 6;
    void setDisplaySurface(in Surface surface) = 7;
    void clearDisplaySurface() = 8;
    void startGfxstream(String instance, int memoryMiB, int diskGiB, int cpuCount,
        boolean internet, int width, int height, int dpi, int refreshRate,
        in ParcelFileDescriptor console) = 9;
    void startProtected(String instance, int memoryMiB, int diskGiB, int cpuCount,
        boolean internet, in ParcelFileDescriptor console) = 10;
}
