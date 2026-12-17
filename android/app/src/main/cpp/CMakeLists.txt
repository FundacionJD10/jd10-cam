cmake_minimum_required(VERSION 3.22.1)
project(jd10cam CXX)

set(NDI_DIR ${CMAKE_CURRENT_SOURCE_DIR}/ndi)
if(NOT EXISTS ${NDI_DIR}/lib/${ANDROID_ABI}/libndi.so OR NOT EXISTS ${NDI_DIR}/include/Processing.NDI.Lib.h)
    message(FATAL_ERROR "NDI SDK not found in ${NDI_DIR}. Run: scripts/fetch_ndi_sdk.sh android")
endif()
# 16 KB page alignment (required on Android 15+ devices with 16 KB pages).
set(PAGE_FLAGS "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")

add_library(ndi SHARED IMPORTED)
set_target_properties(ndi PROPERTIES IMPORTED_LOCATION ${NDI_DIR}/lib/${ANDROID_ABI}/libndi.so)

# Must be loaded before libndi.so; -z global makes its symbols win over libc's.
add_library(hostshim SHARED hostname_shim.cpp)
target_link_options(hostshim PRIVATE ${PAGE_FLAGS} "-Wl,-z,global")
target_link_libraries(hostshim dl)

add_library(jd10cam SHARED ndi_bridge.cpp)
target_include_directories(jd10cam PRIVATE ${NDI_DIR}/include)
target_link_options(jd10cam PRIVATE ${PAGE_FLAGS})
target_link_libraries(jd10cam ndi android log)
