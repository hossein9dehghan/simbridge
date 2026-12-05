/* Build settings of libopus, instead of the file its configure script writes. Why: see UPSTREAM. The encoder's output depends
 * on them: keep them equal to the iPhone's. */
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

#endif
