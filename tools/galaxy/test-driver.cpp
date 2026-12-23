// Exercise the worker's eligibility check without a GPU or a system OpenCL loader.
#include "adreno-driver.h"

#include <cassert>

namespace {
int platform, device;
cl_uint platforms = 1, devices = 1;
const char * name = "QUALCOMM Adreno(TM) 840";
const char * driver = "OpenCL 3.0 QUALCOMM build: 0842.19.3 Compiler E031.50.19.13";
bool truncated, fail;
}  // namespace

cl_int clGetPlatformIDs(cl_uint count, cl_platform_id * output, cl_uint * found) {
    assert(count == 1);
    *output = reinterpret_cast<cl_platform_id>(&platform);
    *found = platforms;
    return CL_SUCCESS;
}

cl_int clGetDeviceIDs(cl_platform_id id, cl_device_type type, cl_uint count, cl_device_id * output, cl_uint * found) {
    assert(id == reinterpret_cast<cl_platform_id>(&platform) && type == CL_DEVICE_TYPE_GPU && count == 1);
    *output = reinterpret_cast<cl_device_id>(&device);
    *found = devices;
    return CL_SUCCESS;
}

cl_int clGetDeviceInfo(cl_device_id id, cl_device_info key, size_t limit, void * data, size_t * length) {
    assert(id == reinterpret_cast<cl_device_id>(&device));
    assert(key == CL_DEVICE_NAME || key == CL_DRIVER_VERSION);
    const char * text = key == CL_DEVICE_NAME ? name : driver;
    *length = std::strlen(text) + 1;
    if (fail || *length > limit) return CL_INVALID_VALUE;
    std::memcpy(data, text, *length);
    if (truncated) --*length;
    return CL_SUCCESS;
}

int main() {
    using zirmeto::approved_driver;
    assert(approved_driver());
    platforms = 2;
    assert(!approved_driver());
    platforms = 1;
    devices = 0;
    assert(!approved_driver());
    devices = 2;
    assert(!approved_driver());
    devices = 1;
    truncated = true;
    assert(!approved_driver());
    truncated = false;
    fail = true;
    assert(!approved_driver());
    fail = false;
    driver = "OpenCL 3.0 QUALCOMM build: 0842.19.3 Compiler E031.50.19.14";
    assert(!approved_driver());
    name = "QUALCOMM Adreno(TM) 830";
    driver = "OpenCL 3.0 QUALCOMM build: commit unknown Compiler E031.47.18.13";
    assert(approved_driver());
    name = "QUALCOMM Adreno(TM) 840";
    assert(!approved_driver());
}
