Alpine-RV 3.20 Live CD (OpenComputers RISC-V)
==============================================

Boot Requirements:
- RISC-V (RV64IMAC) CPU + EEPROM (RISC-V BIOS)
- 192 KiB+ RAM, Tier 1/2/3 GPU & Screen
- Optical Drive holding this Live CD

Quick Commands:
  help        List all built-in commands
  uname -a    Show kernel and architecture
  dmesg       Show kernel boot log
  free        Show memory and energy status
  lsblk       List disks and optical drives
  neofetch    System summary with ASCII logo
  memtest     Quick RAM pattern diagnostic

Optical Drives & Powered Optical Burner:
  Optical Drives (srN) are strictly READ-ONLY.
  Attach a powered Optical Burner (brN) to burn
  CD/DVD/EVD (-R/-RW, 700 MB / 4.7 GB / 8.5 GB):
  1. Run 'cdinfo' to inspect drives, burners,
     power, media type, and burned ISO status.
  2. Run 'isolist' to list server .iso images.
  3. Run 'burniso <file>' to burn a server ISO.
  4. Run 'burn /note.txt hello' to write text.
  5. Run 'burnclone' to burn a bootable copy
     of Alpine-RV onto a writable disc.
  6. Run 'finalize' (-R) or 'erase' (-RW).
  7. Run 'eject [srN|brN]' to eject media.
