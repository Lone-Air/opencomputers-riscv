TinyCore-RV 15 Rescue CD (OpenComputers RISC-V)
================================================

Minimal RAM-resident RV64IMAC+Zicsr rescue and
optical disc mastering environment.

Rescue & Diagnostics:
  memtest     3-pass 64-bit RAM pattern test
  dmesg       Kernel boot log & CSR summary
  free        RAM & OC energy report
  lsblk       Inspect filesystems & CD drives
  lsdev       Enumerate all OC components
  neofetch    Hardware & distro overview

Disc Mastering & Cloning:
  cdinfo             Inspect all optical drives
  burn <path> <txt>  Write a file to CD-R/CD-RW
  burnclone          Clone TinyCore-RV onto a
                     writable CD-R or CD-RW
  erase              Wipe a CD-RW disc
  finalize           Lock a CD-R as read-only
  eject [idx]        Eject optical media
