# bitFlash

Flash a Pixel 10 (frankel) from another Android phone over USB-C. No PC.

Made by Alex Desrosier for bitDroid.

## Flow
1. Flash partitions in fastboot (boot, init_boot, dtbo, vendor_boot, vendor_kernel_boot, vbmeta — current slot)
2. Reboot to recovery
3. Format data (on the Pixel)
4. Sideload the ROM zip
5. (Optional) Advanced → Reboot to recovery, then sideload GApps
6. Reboot

## Brick guards (hard-coded, no override)
- Only writes to a device reporting `product=frankel`
- Only the six partitions above can be flashed. Bootloader, radio, firmware, erase, format, oem and set_active are refused
- Every image header is checked against its partition before anything is written
- ROM zips are refused unless their metadata says `pre-device=frankel` and Android 17+ (anti-rollback)
- Never locks the bootloader unless you type `LOCK MY PIXEL` in Danger zone
