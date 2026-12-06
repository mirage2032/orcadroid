// libslic3r uses nanosvg but leaves its implementation to the GUI (slic3r/GUI/BitmapCache.cpp),
// which this build does not compile.
#define NANOSVG_IMPLEMENTATION
#include "nanosvg/nanosvg.h"
