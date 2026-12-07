// libslic3r uses nanosvg but leaves its implementation to the GUI (slic3r/GUI/BitmapCache.cpp),
// which this build does not compile.
#define NANOSVG_IMPLEMENTATION
#include "nanosvg/nanosvg.h"
// The plate texture (PartPlateList::load_logo_texture) is rasterized as GLTexture::load_from_svg does.
#define NANOSVGRAST_IMPLEMENTATION
#include "nanosvg/nanosvgrast.h"
