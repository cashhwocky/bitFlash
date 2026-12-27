# bitFlash

Flash a Pixel 10 (frankel), 10 Pro (blazer), 10 Pro XL (mustang), 7 Pro (cheetah) or 6a (bluejay) from another Android phone over USB-C. No PC.

Made by Alex Desrosier for bitDroid.

## Flow
1. Flash partitions in fastboot (boot, init_boot, dtbo, vendor_boot, vendor_kernel_boot, vbmeta — current slot)
2. Reboot to recovery
3. Format data (on the Pixel)
4. Sideload the ROM zip
5. (Optional) Advanced → Reboot to recovery, then sideload GApps
6. Reboot

## Brick guards (hard-coded, no override)
- Only writes to a supported device (frankel, blazer, mustang, cheetah, bluejay), each with its own partition list
- Only that device's boot-chain partitions can be flashed (6a: boot, dtbo, vendor_boot, vbmeta). Bootloader, radio, firmware, erase, format, oem and set_active are refused
- Every image header is checked against its partition before anything is written
- ROM zips are refused unless their metadata matches the connected phone (read from recovery) and the minimum Android for it: 17+ (anti-rollback), or 13+ on the 7 Pro
- Never locks the bootloader unless you type `LOCK MY PIXEL` in Danger zone

## Back to stock
1. Download the newest **full OTA** for your Pixel from Google (bitFlash opens the right page).
2. bitFlash checks it's an official `google/` build for your exact phone, a full OTA (not incremental), Android 17+ (13+ on the 7 Pro).
3. In fastboot it unpacks Google's stock boot images from the OTA's `payload.bin` (every SHA-256 verified) and flashes only the safe boot partitions → stock recovery.
4. In stock recovery, it sideloads the same OTA. Google's own installer writes everything (incl. bootloader/radio) and refuses downgrades.
5. Factory reset in recovery, reboot. Relocking is optional, in Danger zone.
