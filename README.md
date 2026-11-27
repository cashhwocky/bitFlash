# bitFlash

Flash a Pixel 10 (frankel), 10 Pro (blazer), 10 Pro XL (mustang) or 6a (bluejay) from another Android phone over USB-C. No PC.

Made by Alex Desrosier for bitDroid.

## Flow
1. Flash partitions in fastboot (boot, init_boot, dtbo, vendor_boot, vendor_kernel_boot, vbmeta — current slot)
2. Reboot to recovery
3. Format data (on the Pixel)
4. Sideload the ROM zip
5. (Optional) Advanced → Reboot to recovery, then sideload GApps
6. Reboot

## Brick guards (hard-coded, no override)
- Only writes to a supported device (frankel, blazer, mustang, bluejay), each with its own partition list
- Only that device's boot-chain partitions can be flashed (6a: boot, dtbo, vendor_boot, vbmeta). Bootloader, radio, firmware, erase, format, oem and set_active are refused
- Every image header is checked against its partition before anything is written
- ROM zips are refused unless their metadata matches the connected phone (read from recovery) and Android 17+ (anti-rollback)
- Never locks the bootloader unless you type `LOCK MY PIXEL` in Danger zone
