Debian-RV 12 Minimal Live CD (OpenComputers)
=============================================

Minimal RV64IMAC+Zicsr Debian console Live CD
booted via EEPROM (RISC-V BIOS) at 0x80004000.

System Commands:
  help        Command reference
  uname -a    Kernel & RV64IMAC info
  dmesg       Kernel boot ring buffer
  free        Memory & energy status
  uptime      System uptime & retired insns
  ls [dir]    List Live CD directory
  cat <file>  Display file contents
  lsblk       List block & optical devices
  lsdev       List all OC components
  neofetch    Debian-RV system summary
  memtest     Quick RAM pattern test

Optical Drive Tools:
  cdinfo             Show disc media & capacity
  burn <path> <txt>  Burn file to CD-R / CD-RW
  burnclone          Clone bootable Debian-RV
                     onto a writable CD-R/CD-RW
  erase              Erase a CD-RW disc
  finalize           Finalize a CD-R read-only
  eject [idx]        Eject disc from drive
