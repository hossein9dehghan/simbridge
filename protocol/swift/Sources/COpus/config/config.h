/* Build settings of libopus, instead of the file its configure script writes. Why: see UPSTREAM. */
#ifndef SIMBRIDGE_OPUS_CONFIG_H
#define SIMBRIDGE_OPUS_CONFIG_H

#define OPUS_BUILD 1
#define PACKAGE_VERSION "1.6.1"
#define FIXED_POINT 1
#define DISABLE_FLOAT_API 1
#define VAR_ARRAYS 1
#define ENABLE_HARDENING 1
#define HAVE_LRINT 1
#define HAVE_LRINTF 1
/* Debug builds are not optimized, and still many times faster than real time. */
#define OPUS_WILL_BE_SLOW 1

/* Xcode warns by default where upstream's compilers do not. The values are lengths inside a packet and normalized energies. */
#if defined(__clang__)
#pragma clang diagnostic ignored "-Wshorten-64-to-32"
#endif

#endif
