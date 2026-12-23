#pragma once

#define CL_TARGET_OPENCL_VERSION 120
#include <CL/cl.h>

#include <cstring>

namespace zirmeto {

// Android can keep the same Build.ID across an update to the OpenCL compiler.
// The device name alone does not tell us which compiler will build our kernels.
inline bool tested_adreno(const char * name, const char * driver) {
    return (std::strcmp(name, "QUALCOMM Adreno(TM) 830") == 0 &&
            std::strcmp(driver, "OpenCL 3.0 QUALCOMM build: commit unknown Compiler E031.47.18.13") == 0) ||
           (std::strcmp(name, "QUALCOMM Adreno(TM) 840") == 0 &&
            std::strcmp(driver, "OpenCL 3.0 QUALCOMM build: 0842.19.3 Compiler E031.50.19.13") == 0);
}

template <size_t N>
bool read_info(cl_device_id gpu, cl_device_info key, char (&value)[N]) {
    size_t size = 0;
    return clGetDeviceInfo(gpu, key, N, value, &size) == CL_SUCCESS &&
           size > 1 && size <= N && value[size - 1] == '\0' && std::strlen(value) + 1 == size;
}

// Run only in the worker. If device choice would be ambiguous, leave this job
// on CPU before opening the model or compiling any GPU programs.
inline bool approved_driver() {
    cl_platform_id platform = nullptr;
    cl_device_id gpu = nullptr;
    cl_uint count = 0;
    if (clGetPlatformIDs(1, &platform, &count) != CL_SUCCESS || count != 1 || !platform) return false;
    count = 0;
    if (clGetDeviceIDs(platform, CL_DEVICE_TYPE_GPU, 1, &gpu, &count) != CL_SUCCESS || count != 1 || !gpu) {
        return false;
    }
    char name[128] = {};
    char driver[256] = {};
    return read_info(gpu, CL_DEVICE_NAME, name) && read_info(gpu, CL_DRIVER_VERSION, driver) &&
           tested_adreno(name, driver);
}

}  // namespace zirmeto
