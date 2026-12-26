package io.github.cordihost.avf;

import android.os.ParcelFileDescriptor;

// No shell command, path, executable, VM configuration or arbitrary file argument.
interface IVirtualMachineHost {
    void destroy() = 16777114;
    String probe() = 1;
    void start(String instance, int memoryMiB, int diskGiB, int cpuCount, boolean internet, in ParcelFileDescriptor console) = 2;
    void stop() = 3;
    int diskCapacity(String instance) = 4;
    void deleteDisk(String instance) = 5;
    int fixedCpuLimit() = 6;
}
