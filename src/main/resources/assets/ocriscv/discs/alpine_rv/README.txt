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

Optical Disc Burning:
  1. Connect a 2nd Optical Drive with a blank
     CD-R or CD-RW disc.
  2. Run 'cdinfo' to inspect inserted media.
  3. Run 'burn /note.txt hello' to write text.
  4. Run 'burnclone' to burn a bootable copy
     of Alpine-RV onto your CD-R / CD-RW.
  5. Run 'finalize' (CD-R) or 'erase' (CD-RW).
  6. Run 'eject' to remove the burned disc.
