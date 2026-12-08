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

Optical Drive & Powered Burner Tools:
  (optical_drive is read-only; burning requires
   a powered optical_burner component.)
  cdinfo             Inspect drives & burners
  isolist            List server .iso images
  burniso <file>     Burn server ISO to disc
  burn <path> <txt>  Burn file to -R/-RW disc
  burnclone          Clone bootable Debian-RV
                     onto a writable disc
  erase              Erase a CD/DVD/EVD-RW disc
  finalize           Finalize a -R disc RO
  eject [srN|brN]    Eject disc from drive/brn
