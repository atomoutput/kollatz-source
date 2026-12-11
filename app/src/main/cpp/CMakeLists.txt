cmake_minimum_required(VERSION 3.22.1)
project(kollatz_audio)

add_library(kollatz_audio SHARED
    audio_engine.cpp
)

# -O2 in every variant, debug included. The audio callback has a deadline measured in
# hundreds of microseconds; an unoptimised build does not merely run slower, it
# under-runs, and then a debug session is spent chasing a glitch the release never had.
#
# Deliberately NOT -ffast-math. It implies -ffinite-math-only, which licenses the compiler
# to assume no operand is ever infinite or NaN — and therefore to delete the finiteness
# guard in walk.h that the Cauchy drift law depends on. Cauchy is unbounded by design; the
# guard is there because a NaN in a breakpoint is silence for the rest of the session, not
# one dull sample. It also permits reassociation, which would make the golden vectors in
# src/test/cpp meaningless: they assert that this code and the Kotlin Walk agree bit for
# bit, and that claim needs the arithmetic to happen in the order it is written.
target_compile_options(kollatz_audio PRIVATE
    -O2 -Wall -Wextra
    # Each function and datum in its own section so the linker can drop what nothing
    # reaches — without this the static libc++ arrives whole.
    -ffunction-sections -fdata-sections
)
target_link_options(kollatz_audio PRIVATE -Wl,--gc-sections -Wl,--as-needed)

# 16 KB pages. Play refuses updates whose libraries are not 16 KB aligned from 2027-02-01,
# and a 16 KB device runs a 4 KB-aligned library only in compatibility mode. NDK r28 aligns
# this way by default; r27, which is pinned here, needs telling. common-page-size also puts
# the end of RELRO on a 16 KB boundary. Check with `llvm-objdump -p`: every LOAD is 2**14.
target_link_options(kollatz_audio PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)

# aaudio is part of the platform from API 26, which is this project's minSdk, so there is
# nothing to bundle and nothing to declare as a dependency.
#
# Oboe was tried first and measured: it wraps this same API, and its prefab package is
# built against the shared STL, so taking it meant shipping libc++_shared.so as well —
# 1558 KB per user against 15 KB for this. The workarounds it carries for stream bugs on
# untested handsets are real, and the disconnect handling it would have supplied is
# written out by hand in audio_engine.cpp instead. Revisit if a device turns up that
# AAudio handles badly; the API surface is close enough that swapping is one file.
target_link_libraries(kollatz_audio aaudio log)

# ---- Ableton Link ------------------------------------------------------------------------
#
# A library of its own, so the audio engine above keeps -fno-exceptions: Link and Asio throw
# and catch inside themselves, and an exception that escapes with no unwinder is an abort.
# It is loaded only when Link is first enabled, so a user who never switches it on never opens
# a socket. Both libraries carry their own static libc++, which is safe because nothing C++
# crosses between them: each talks only to Kotlin, through JNI.
#
# Headers only, vendored in third_party/ with their licences; third_party/README.md says which
# upstream commits they are and how to update them. The defines are the ones Link's own CMake
# (cmake_include/ConfigureAbletonLink.cmake, ConfigureAsioStandalone.cmake) sets for Android.
add_library(kollatz_link SHARED
    link_session.cpp
)
# SYSTEM, so -Wall -Wextra judge this project's code and not Asio's.
target_include_directories(kollatz_link SYSTEM PRIVATE
    third_party/link/include
    third_party/asio/include
)
target_compile_definitions(kollatz_link PRIVATE
    LINK_PLATFORM_UNIX=1
    LINK_PLATFORM_LINUX=1
    ASIO_STANDALONE=1
    ASIO_NO_TYPEID=1
    # Asio inside a namespace of Link's own, as Link's build puts it, named for the version.
    ASIO_VERSION_NAMESPACE=link_asio_1_38_2
)
target_compile_options(kollatz_link PRIVATE
    -O2 -Wall -Wextra
    # After the -fno-exceptions every target gets from build.gradle.kts, so this one wins.
    -fexceptions
    -ffunction-sections -fdata-sections
)
target_link_options(kollatz_link PRIVATE
    -Wl,--gc-sections -Wl,--as-needed
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)
target_link_libraries(kollatz_link atomic log)
