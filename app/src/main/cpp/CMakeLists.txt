cmake_minimum_required(VERSION 3.22.1)
project(focusproc CXX)

add_library(focusproc SHARED focusproc.cpp panosphere.cpp)
target_compile_options(focusproc PRIVATE -Wall -Wextra -ffast-math)
# A panorama's canvas is tens of megabytes: when the phone has no room for it, that has to come back as an
# error to the app and not end it. The rest is built without exceptions.
set_source_files_properties(panosphere.cpp PROPERTIES COMPILE_FLAGS "-fexceptions")
target_link_libraries(focusproc log jnigraphics)
target_link_options(focusproc PRIVATE "-Wl,-z,max-page-size=16384")
