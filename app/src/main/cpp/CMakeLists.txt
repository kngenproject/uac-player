cmake_minimum_required(VERSION 3.22.1)
project(uac C CXX)
set(L ${CMAKE_CURRENT_SOURCE_DIR}/libusb)
add_library(usb STATIC
    ${L}/libusb/core.c
    ${L}/libusb/descriptor.c
    ${L}/libusb/hotplug.c
    ${L}/libusb/io.c
    ${L}/libusb/strerror.c
    ${L}/libusb/sync.c
    ${L}/libusb/os/events_posix.c
    ${L}/libusb/os/linux_usbfs.c
    ${L}/libusb/os/linux_netlink.c
    ${L}/libusb/os/threads_posix.c)
target_include_directories(usb PUBLIC ${L}/libusb ${L}/android)
add_library(uac SHARED usbaudio.cpp)
target_link_libraries(uac usb log)
