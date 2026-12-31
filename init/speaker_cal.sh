#!/vendor/bin/sh
#
# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#

# Factory calibration of the top and bottom speakers
set -- $(od -An -tu4 -N8 /mnt/vendor/persist/audio/crus_calr.bin)

for r in "$1" "$2"; do
    [ "$r" -ge 8000 ] && [ "$r" -le 12000 ] || exit 1
done

# The driver keeps the values and gives them to the amplifiers on playback
tinymix "T DSP Set CAL_R" "$1"
tinymix "B DSP Set CAL_R" "$2"
