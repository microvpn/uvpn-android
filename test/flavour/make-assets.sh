#!/bin/bash
# SPDX-License-Identifier: MPL-2.0
# The example flavour's icon and logo, drawn with ImageMagick: a blue
# square with a white ring (icon.png, 512 px) and the white ring alone
# (logo.png, 256 px, transparent).  Run again only to change them.
set -euo pipefail
cd "$(dirname "$0")"
magick -size 512x512 xc:'#2F6FEB' -fill none -stroke white -strokewidth 44 \
    -draw 'circle 256,256 256,116' -strip icon.png
magick -size 256x256 xc:none -fill none -stroke white -strokewidth 24 \
    -draw 'circle 128,128 128,48' -fill white -stroke none \
    -draw 'circle 128,128 128,98' -strip logo.png
