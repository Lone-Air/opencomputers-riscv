#ifndef LINUX_CD_DISTROS_H
#define LINUX_CD_DISTROS_H

#if defined(DISTRO_ALPINE)

#define DISTRO_NAME          "Alpine-RV 3.20 Live CD"
#define DISTRO_SHORT         "Alpine-RV 3.20"
#define DISTRO_HOST          "alpine-rv"
#define DISTRO_KERNEL_VER    "6.6.40-alpine-rv64"
#define DISTRO_BANNER        "[    0.000000] Linux version 6.6.40-alpine-rv64 (RV64IMAC+Zicsr)"
#define DISTRO_UNAME_OS      "Linux"
#define DISTRO_PROMPT        "alpine-rv:~# "
#define DISTRO_LABEL         "Alpine-RV 3.20"
#define DISTRO_COLOR_PRIMARY 0x55FFFF
#define DISTRO_COLOR_ACCENT  0x00CCCC
#define DISTRO_BEEP_FREQ     1046

static const char *const DISTRO_LOGO[7] = {
    "   /\\ /\\        ",
    "  // \\  \\       ",
    " //   \\  \\      ",
    "//  /\\ \\  \\     ",
    "\\\\ /  \\ \\ /     ",
    " \\/    \\_/      ",
    "  ALPINE-RV     "
};

#elif defined(DISTRO_TINYCORE)

#define DISTRO_NAME          "TinyCore-RV 15 Rescue CD"
#define DISTRO_SHORT         "TinyCore-RV 15"
#define DISTRO_HOST          "tinycore-rv"
#define DISTRO_KERNEL_VER    "6.6.40-tinycore-rv64"
#define DISTRO_BANNER        "[    0.000000] Linux version 6.6.40-tinycore-rv64 (RV64IMAC+Zicsr)"
#define DISTRO_UNAME_OS      "GNU/Linux"
#define DISTRO_PROMPT        "tc@tinycore-rv:~$ "
#define DISTRO_LABEL         "TinyCore-RV 15"
#define DISTRO_COLOR_PRIMARY 0x55FF55
#define DISTRO_COLOR_ACCENT  0xFFFF55
#define DISTRO_BEEP_FREQ     1318

static const char *const DISTRO_LOGO[7] = {
    "  .------.      ",
    " /  .--.  \\     ",
    "|  ( TC )  |    ",
    " \\  '--'  /     ",
    "  '------'      ",
    " TINYCORE-RV    ",
    "  RESCUE CD     "
};

#elif defined(DISTRO_DEBIAN)

#define DISTRO_NAME          "Debian-RV 12 Minimal Live CD"
#define DISTRO_SHORT         "Debian-RV 12"
#define DISTRO_HOST          "debian-rv"
#define DISTRO_KERNEL_VER    "6.6.40-debian-rv64"
#define DISTRO_BANNER        "[    0.000000] Linux version 6.6.40-debian-rv64 (RV64IMAC+Zicsr)"
#define DISTRO_UNAME_OS      "GNU/Linux"
#define DISTRO_PROMPT        "root@debian-rv:~# "
#define DISTRO_LABEL         "Debian-RV 12"
#define DISTRO_COLOR_PRIMARY 0xFF5555
#define DISTRO_COLOR_ACCENT  0xFF9999
#define DISTRO_BEEP_FREQ     880

static const char *const DISTRO_LOGO[7] = {
    "   ,---._       ",
    " ,'  __  `.     ",
    "/  ,'  `.  \\    ",
    "|  |  `-'  |    ",
    "\\  `.     /     ",
    " `._ `---'      ",
    "  DEBIAN-RV     "
};

#else
#error "Define one of DISTRO_ALPINE, DISTRO_TINYCORE, or DISTRO_DEBIAN"
#endif

#endif /* LINUX_CD_DISTROS_H */
