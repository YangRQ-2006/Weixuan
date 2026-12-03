cmake_minimum_required(VERSION 3.22)
project(weixuan_qnn CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(QNN_INC ${CMAKE_CURRENT_SOURCE_DIR}/include ${CMAKE_CURRENT_SOURCE_DIR}/include/QNN)

# App 用的 JNI 库
add_library(weixuan_qnn SHARED qnn_runner.cpp qnn_core.cpp)
target_include_directories(weixuan_qnn PRIVATE ${QNN_INC})
target_link_libraries(weixuan_qnn log dl)
target_compile_options(weixuan_qnn PRIVATE -O2 -fvisibility=hidden)

# 真机测试 CLI（不进 APK，只用于设备侧验证整条出图链路）
add_executable(qnn_cli qnn_cli.cpp qnn_core.cpp)
target_include_directories(qnn_cli PRIVATE ${QNN_INC})
target_link_libraries(qnn_cli log dl)
target_compile_options(qnn_cli PRIVATE -O2)
