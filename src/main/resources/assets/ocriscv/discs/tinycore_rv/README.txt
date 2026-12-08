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

Disc Mastering & Powered Optical Burner:
  (Optical Drives srN are read-only; attach a
   powered Optical Burner brN for burning.)
  cdinfo             Inspect drives & burners
  isolist            List server .iso images
  burniso <file>     Burn server ISO to disc
  burn <path> <txt>  Write file to -R/-RW disc
  burnclone          Clone TinyCore-RV onto a
                     writable CD/DVD/EVD disc
  erase              Wipe a CD/DVD/EVD-RW disc
  finalize           Lock a CD/DVD/EVD-R RO
  eject [srN|brN]    Eject optical media
