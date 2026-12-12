#!/usr/bin/env python3
"""oc-burn / py_burn.py - Zero-dependency pure-Python 3 Linux SCSI MMC-3/5 optical disc burner.

Uses Linux SG_IO ioctl directly on /dev/srX (no xorriso, growisofs, wodim, or sg.ko required).
Works out-of-the-box on Alpine Linux riscv64 with OpenComputers RISC-V Optical Disc Burner.

When no device path is given, automatically selects the first writable Optical Disc Burner
in /dev/sr0..sr7.

Usage:
  oc-burn list
  oc-burn info  [/dev/srX]
  oc-burn burn  <image.iso> [/dev/srX] [--blank] [--test] [--no-finalize]
  oc-burn burn  [/dev/srX] <image.iso> [--blank] [--test] [--no-finalize]
  oc-burn blank [/dev/srX] [--format]
  oc-burn close [/dev/srX] [--track-only]
"""

import array
import errno
import fcntl
import os
import stat
import struct
import sys

SG_IO = 0x2285
SG_DXFER_NONE = -1
SG_DXFER_TO_DEV = -2
SG_DXFER_FROM_DEV = -3

SECTOR_SIZE = 2048
CHUNK_SECTORS = 32  # 64 KiB per WRITE_10 transfer
MAX_SR_DEVICES = 8

PROFILE_NAMES = {
    0x0000: "No Media",
    0x0008: "CD-ROM",
    0x0009: "CD-R",
    0x000A: "CD-RW",
    0x0010: "DVD-ROM",
    0x0011: "DVD-R",
    0x0014: "DVD-RW",
    0x0040: "BD-ROM (EVD-ROM)",
    0x0041: "BD-R (EVD-R)",
    0x0043: "BD-RE (EVD-RW)",
}

DISC_STATUS_NAMES = {
    0: "Empty (Blank)",
    1: "Incomplete (Appendable)",
    2: "Complete (Finalized/Closed)",
    3: "Other",
}

SESSION_STATUS_NAMES = {
    0: "Empty",
    1: "Incomplete",
    2: "Damaged",
    3: "Complete",
}


class ScsiError(RuntimeError):
    def __init__(self, op_name, status, sk, asc, ascq):
        self.op_name = op_name
        self.status = status
        self.sk = sk
        self.asc = asc
        self.ascq = ascq
        hint = describe_sense(sk, asc, ascq)
        super(ScsiError, self).__init__(
            "%s failed: SCSI status=0x%02x sense=%02x/%02x/%02x (%s)"
            % (op_name, status, sk, asc, ascq, hint)
        )


def describe_sense(sk, asc, ascq):
    if sk == 0x02 and asc == 0x3A:
        return "MEDIUM NOT PRESENT (insert a disc into the Optical Burner)"
    if sk == 0x02 and asc == 0x04 and ascq == 0x00:
        return "NOT READY / INSUFFICIENT OC POWER (supply OC energy to the Optical Burner)"
    if sk == 0x02 and asc == 0x04 and ascq == 0x07:
        return "NOT READY / BURNER BUSY (GUI burn in progress)"
    if sk == 0x05 and asc == 0x20:
        return "INVALID COMMAND OPCODE (target is not an Optical Burner)"
    if sk == 0x05 and asc == 0x21:
        return "LBA OUT OF RANGE (image exceeds disc capacity)"
    if sk == 0x05 and asc == 0x24:
        return "INVALID FIELD IN CDB (blank disc or unsupported parameter)"
    if sk == 0x05 and asc == 0x26:
        return "INVALID FIELD IN PARAMETER LIST"
    if sk == 0x06 and asc == 0x28:
        return "UNIT ATTENTION / MEDIUM MAY HAVE CHANGED"
    if sk == 0x07 and asc == 0x27:
        return "WRITE PROTECTED (read-only drive, ROM, finalized -R, or non-erasable disc)"
    if sk == 0x08:
        return "BLANK CHECK (unwritten sector)"
    return "SCSI check condition"


def sg_io(fd, cdb, direction, data=None, read_len=0, timeout_ms=30000, op_name="SCSI"):
    """Issue a raw SCSI CDB via Linux SG_IO ioctl (supports 64-bit & 32-bit little-endian)."""
    cdb_arr = array.array("B", cdb)
    sb_arr = array.array("B", [0] * 64)

    if direction == SG_DXFER_TO_DEV:
        buf_arr = array.array("B", data if data is not None else b"")
        dxfer_len = len(buf_arr)
        dxfer_ptr = buf_arr.buffer_info()[0] if dxfer_len > 0 else 0
    elif direction == SG_DXFER_FROM_DEV:
        buf_arr = array.array("B", [0] * read_len)
        dxfer_len = read_len
        dxfer_ptr = buf_arr.buffer_info()[0] if read_len > 0 else 0
    else:
        buf_arr = array.array("B")
        dxfer_len = 0
        dxfer_ptr = 0

    cmd_ptr = cdb_arr.buffer_info()[0]
    sb_ptr = sb_arr.buffer_info()[0]

    is_64bit = sys.maxsize > 0xFFFFFFFF
    if is_64bit:
        # struct sg_io_hdr on 64-bit Linux (88 bytes)
        fmt = "=iiBBHIQQQIIi4xQBBBBHHiII4x"
        hdr = bytearray(
            struct.pack(
                fmt,
                ord("S"),
                direction,
                len(cdb_arr),
                len(sb_arr),
                0,
                dxfer_len,
                dxfer_ptr,
                cmd_ptr,
                sb_ptr,
                timeout_ms,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
            )
        )
    else:
        # struct sg_io_hdr on 32-bit Linux (64 bytes)
        fmt = "=iiBBHIIIIIIiIBBBBHHiII"
        hdr = bytearray(
            struct.pack(
                fmt,
                ord("S"),
                direction,
                len(cdb_arr),
                len(sb_arr),
                0,
                dxfer_len,
                dxfer_ptr,
                cmd_ptr,
                sb_ptr,
                timeout_ms,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
            )
        )

    fcntl.ioctl(fd, SG_IO, hdr, True)
    fields = struct.unpack(fmt, hdr)
    scsi_status = fields[13]
    sb_len_wr = fields[16]
    host_status = fields[17]
    driver_status = fields[18]
    resid = fields[19]

    sense = bytes(sb_arr[:sb_len_wr])
    sk = (sense[2] & 0x0F) if len(sense) > 2 else 0
    asc = sense[12] if len(sense) > 12 else 0
    ascq = sense[13] if len(sense) > 13 else 0

    if host_status != 0 or driver_status != 0:
        if scsi_status == 0 and sb_len_wr == 0:
            raise RuntimeError(
                "%s transport error: host_status=0x%x driver_status=0x%x"
                % (op_name, host_status, driver_status)
            )

    if scsi_status != 0:
        raise ScsiError(op_name, scsi_status, sk, asc, ascq)

    if direction == SG_DXFER_FROM_DEV:
        actual = max(0, read_len - max(0, resid))
        return bytes(buf_arr[:actual])
    return b""


def sg_io_retry_ua(fd, cdb, direction, data=None, read_len=0, timeout_ms=30000, op_name="SCSI"):
    """Retry once automatically if the drive delivers a latched UNIT_ATTENTION."""
    try:
        return sg_io(fd, cdb, direction, data, read_len, timeout_ms, op_name)
    except ScsiError as err:
        if err.sk == 0x06:
            return sg_io(fd, cdb, direction, data, read_len, timeout_ms, op_name)
        raise


def format_bytes(num_bytes):
    if num_bytes < 1024:
        return "%d B" % num_bytes
    if num_bytes < 1024 * 1024:
        return "%.1f KiB" % (num_bytes / 1024.0)
    if num_bytes < 1000 * 1000 * 1000:
        return "%.2f MiB" % (num_bytes / (1024.0 * 1024.0))
    return "%.2f GB" % (num_bytes / 1e9)


def scsi_inquiry(fd):
    raw = sg_io_retry_ua(fd, bytes([0x12, 0, 0, 0, 36, 0]), SG_DXFER_FROM_DEV, read_len=36, op_name="INQUIRY")
    vendor = raw[8:16].decode("ascii", "replace").strip()
    product = raw[16:32].decode("ascii", "replace").strip()
    rev = raw[32:36].decode("ascii", "replace").strip()
    return vendor, product, rev


def scsi_get_profile(fd):
    raw = sg_io_retry_ua(
        fd, bytes([0x46, 0, 0, 0, 0, 0, 0, 0, 16, 0]), SG_DXFER_FROM_DEV, read_len=16, op_name="GET_CONFIGURATION"
    )
    if len(raw) >= 8:
        return struct.unpack(">H", raw[6:8])[0]
    return 0


def scsi_mode_sense_2a(fd):
    raw = sg_io_retry_ua(
        fd, bytes([0x5A, 0x08, 0x2A, 0, 0, 0, 0, 0, 64, 0]), SG_DXFER_FROM_DEV, read_len=64, op_name="MODE_SENSE_10(2A)"
    )
    wp = (raw[3] & 0x80) != 0 if len(raw) > 3 else True
    bd_len = struct.unpack(">H", raw[6:8])[0] if len(raw) >= 8 else 0
    off = 8 + bd_len
    caps_read = raw[off + 2] if len(raw) > off + 2 else 0
    caps_write = raw[off + 3] if len(raw) > off + 3 else 0
    return wp, caps_read, caps_write


def scsi_read_disc_info(fd):
    raw = sg_io_retry_ua(
        fd, bytes([0x51, 0, 0, 0, 0, 0, 0, 0, 34, 0]), SG_DXFER_FROM_DEV, read_len=34, op_name="READ_DISC_INFO"
    )
    b2 = raw[2] if len(raw) > 2 else 0
    return {
        "disc_status": b2 & 0x03,
        "session_status": (b2 >> 2) & 0x03,
        "erasable": (b2 & 0x10) != 0,
        "uru": (raw[7] & 0x20) != 0 if len(raw) > 7 else False,
    }


def scsi_read_track_info(fd, track=1):
    # 10-byte CDB layout: [0x52, addrType=1, track(4B), reserved(1B), allocLen(2B), control(1B)]
    cdb = struct.pack(">BBIBHB", 0x52, 0x01, track, 0, 36, 0)
    raw = sg_io_retry_ua(fd, cdb, SG_DXFER_FROM_DEV, read_len=36, op_name="READ_TRACK_INFO")
    return {
        "blank": (raw[6] & 0x40) != 0,
        "nwa_v": (raw[7] & 0x01) != 0,
        "lra_v": (raw[7] & 0x02) != 0,
        "track_start": struct.unpack(">I", raw[8:12])[0],
        "nwa": struct.unpack(">I", raw[12:16])[0],
        "free_blocks": struct.unpack(">I", raw[16:20])[0],
        "track_size": struct.unpack(">I", raw[24:28])[0],
        "lra": struct.unpack(">I", raw[28:32])[0],
    }


def scsi_set_write_params(fd, test_write=False, write_type=1):
    # MODE_SELECT_10 (0x55) with 8-byte header + 52-byte Mode Page 0x05
    page = bytearray(52)
    page[0] = 0x05
    page[1] = 0x32
    page[2] = (write_type & 0x0F) | (0x10 if test_write else 0x00)
    page[3] = 0x04  # Track Mode 4 (Data)
    page[4] = 0x08  # Data Block Type 8 (Mode 1, 2048B)
    page[13] = 16
    page[15] = 150
    param_list = bytes(8) + bytes(page)
    cdb = struct.pack(">BB5xHB", 0x55, 0x10, len(param_list), 0)
    sg_io_retry_ua(fd, cdb, SG_DXFER_TO_DEV, data=param_list, op_name="MODE_SELECT_10(05)")


def scsi_write_10(fd, lba, data):
    sectors = len(data) // SECTOR_SIZE
    cdb = struct.pack(">BBI B H B", 0x2A, 0, lba, 0, sectors, 0)
    sg_io(fd, cdb, SG_DXFER_TO_DEV, data=data, timeout_ms=60000, op_name="WRITE_10(LBA=%d)" % lba)


def scsi_sync_cache(fd):
    sg_io_retry_ua(fd, bytes([0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0]), SG_DXFER_NONE, op_name="SYNCHRONIZE_CACHE_10")


def scsi_close_track_session(fd, close_func, track_num=1):
    # 10-byte CLOSE TRACK/SESSION CDB: [0x5B, Immed, CloseFunc, res, trackHi, trackLo, res, res, res, ctrl]
    cdb = struct.pack(">BBBBH3xB", 0x5B, 0x00, close_func & 0x07, 0, track_num, 0)
    sg_io_retry_ua(fd, cdb, SG_DXFER_NONE, timeout_ms=60000, op_name="CLOSE_TRACK_SESSION(0x%02x)" % close_func)


def scsi_blank(fd, blank_type=1):
    cdb = bytes([0xA1, blank_type & 0x07, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0])
    sg_io_retry_ua(fd, cdb, SG_DXFER_NONE, timeout_ms=60000, op_name="BLANK")


def scsi_format_unit(fd):
    # 4-byte format list header + 8-byte descriptor
    fmt_list = bytes([0x00, 0x02, 0x00, 0x08, 0, 0, 0, 0, 0x00, 0x00, 0x08, 0x00])
    cdb = bytes([0x04, 0x11, 0, 0, 0, 0])
    sg_io_retry_ua(fd, cdb, SG_DXFER_TO_DEV, data=fmt_list, timeout_ms=60000, op_name="FORMAT_UNIT")


def read_sysfs_ro(device):
    base = os.path.basename(device)
    ro_path = "/sys/block/%s/ro" % base
    if not os.path.isfile(ro_path):
        return None
    try:
        with open(ro_path, "r") as fp:
            val = fp.read().strip()
            if val in ("0", "1"):
                return val == "1"
    except OSError:
        pass
    return None


def probe_optical_device(device):
    """Probe a /dev/sr* optical device via read-only SG_IO and sysfs. Returns dict or None."""
    try:
        fd = os.open(device, os.O_RDONLY | os.O_NONBLOCK)
    except OSError:
        return None
    try:
        vendor, product, rev = scsi_inquiry(fd)
        profile = scsi_get_profile(fd)
        wp, caps_r, caps_w = scsi_mode_sense_2a(fd)
        sys_ro = read_sysfs_ro(device)
        return {
            "device": device,
            "vendor": vendor,
            "product": product,
            "rev": rev,
            "profile": profile,
            "wp": wp,
            "caps_r": caps_r,
            "caps_w": caps_w,
            "is_burner": caps_w != 0,
            "sys_ro": sys_ro,
        }
    except (ScsiError, OSError, RuntimeError):
        return None
    finally:
        os.close(fd)


def scan_optical_devices():
    """Scan /dev/sr0..sr7 and return probed metadata for every accessible optical device."""
    found = []
    for idx in range(MAX_SR_DEVICES):
        dev = "/dev/sr%d" % idx
        if not os.path.exists(dev):
            continue
        info = probe_optical_device(dev)
        if info is not None:
            found.append(info)
    return found


def detect_default_device(require_burner=True):
    """Auto-detect the best default optical device in /dev/sr0..sr7."""
    devs = scan_optical_devices()
    # 1. Prefer a writable Optical Burner that currently has media inserted.
    for d in devs:
        if d["is_burner"] and d["profile"] != 0x0000:
            return d["device"]
    # 2. Next, prefer any writable Optical Burner (even with an empty tray).
    for d in devs:
        if d["is_burner"]:
            return d["device"]
    # 3. For read-only inspection, fall back to the first present optical drive.
    if not require_burner and devs:
        return devs[0]["device"]
    return "/dev/sr0"


def print_optical_devices_diagnostic(stream=sys.stderr, devs=None):
    """Print all detected /dev/sr* devices (Vendor/Product/RO/Media) for quick troubleshooting."""
    if devs is None:
        devs = scan_optical_devices()
    if not devs:
        print("Detected /dev/sr* devices: none (ensure virtio_scsi and sr_mod are loaded).", file=stream)
        return
    print("Detected optical devices (/dev/sr*):", file=stream)
    for d in devs:
        role = "BURNER (writable)" if d["is_burner"] else "READ-ONLY drive"
        if d["sys_ro"] is not None:
            ro_str = "ro=%d" % (1 if d["sys_ro"] else 0)
        else:
            ro_str = "wp=%d" % (1 if d["wp"] else 0)
        prof_name = PROFILE_NAMES.get(d["profile"], "0x%04x" % d["profile"])
        print(
            "  %s : %s %s [%s, %s, media=%s]"
            % (d["device"], d["vendor"], d["product"], role, ro_str, prof_name),
            file=stream,
        )


def is_device_path_arg(arg):
    """Return True if arg appears to be a device node path (e.g. /dev/sr0) rather than an ISO file."""
    if arg.startswith("/dev/"):
        return True
    try:
        st = os.stat(arg)
        return stat.S_ISBLK(st.st_mode) or stat.S_ISCHR(st.st_mode)
    except OSError:
        return False


def open_rw_or_diagnose(device):
    """Open optical device read-write, printing all /dev/sr* diagnostics on EROFS/ENOENT/EACCES."""
    try:
        return os.open(device, os.O_RDWR | os.O_NONBLOCK)
    except OSError as err:
        if err.errno == errno.EROFS:
            print("Error: %s is read-only (cannot open read-write)." % device, file=sys.stderr)
        else:
            print("Error: cannot open %s read-write: %s" % (device, err), file=sys.stderr)
        print_optical_devices_diagnostic(sys.stderr)
        return None


def cmd_list():
    devs = scan_optical_devices()
    print_optical_devices_diagnostic(sys.stdout, devs=devs)
    return 0


def cmd_info(device):
    try:
        fd = os.open(device, os.O_RDONLY | os.O_NONBLOCK)
    except OSError as err:
        print("Error: cannot open %s: %s" % (device, err), file=sys.stderr)
        print_optical_devices_diagnostic(sys.stderr)
        return 1
    try:
        vendor, product, rev = scsi_inquiry(fd)
        profile = scsi_get_profile(fd)
        wp, caps_r, caps_w = scsi_mode_sense_2a(fd)

        print("Device       : %s" % device)
        print("Drive        : %s %s (rev %s)" % (vendor, product, rev))
        print("Burner Caps  : read=0x%02x write=0x%02x (writable_drive=%s, media_wp=%s)" % (
            caps_r, caps_w, "yes" if (caps_w != 0) else "no", "yes" if wp else "no"
        ))
        print("Profile      : 0x%04x (%s)" % (profile, PROFILE_NAMES.get(profile, "Unknown")))

        if profile == 0x0000:
            print("Disc Status  : Empty tray (no disc inserted)")
            devs = scan_optical_devices()
            if len(devs) > 1:
                print_optical_devices_diagnostic(sys.stdout, devs=devs)
            return 0

        di = scsi_read_disc_info(fd)
        print("Disc Status  : %s | Session: %s | Erasable: %s" % (
            DISC_STATUS_NAMES.get(di["disc_status"], str(di["disc_status"])),
            SESSION_STATUS_NAMES.get(di["session_status"], str(di["session_status"])),
            "yes" if di["erasable"] else "no",
        ))
        try:
            ti = scsi_read_track_info(fd, 1)
            print("Track 1      : blank=%s start=%d nwa=%d(valid=%s) free=%d (%s) size=%d (%s)" % (
                "yes" if ti["blank"] else "no",
                ti["track_start"],
                ti["nwa"],
                "yes" if ti["nwa_v"] else "no",
                ti["free_blocks"],
                format_bytes(ti["free_blocks"] * SECTOR_SIZE),
                ti["track_size"],
                format_bytes(ti["track_size"] * SECTOR_SIZE),
            ))
        except ScsiError as err:
            print("Track 1      : unavailable (%s)" % err)

        if caps_w == 0:
            devs = scan_optical_devices()
            if len(devs) > 1:
                print_optical_devices_diagnostic(sys.stdout, devs=devs)
    finally:
        os.close(fd)
    return 0


def cmd_burn(iso_path, device, test_write=False, finalize=True, auto_blank=False):
    if not os.path.isfile(iso_path):
        print("Error: ISO file not found: %s" % iso_path, file=sys.stderr)
        return 1
    iso_size = os.path.getsize(iso_path)
    if iso_size == 0:
        print("Error: ISO file is empty: %s" % iso_path, file=sys.stderr)
        return 1
    total_sectors = (iso_size + SECTOR_SIZE - 1) // SECTOR_SIZE

    fd = open_rw_or_diagnose(device)
    if fd is None:
        return 1
    try:
        vendor, product, _ = scsi_inquiry(fd)
        profile = scsi_get_profile(fd)
        _, _, caps_w = scsi_mode_sense_2a(fd)
        if caps_w == 0:
            print("Error: %s (%s %s) is a read-only optical drive." % (device, vendor, product), file=sys.stderr)
            print_optical_devices_diagnostic(sys.stderr)
            return 1
        if profile == 0x0000:
            print("Error: no disc inserted in %s." % device, file=sys.stderr)
            print_optical_devices_diagnostic(sys.stderr)
            return 1

        di = scsi_read_disc_info(fd)
        ti = scsi_read_track_info(fd, 1)
        if auto_blank and (not ti["blank"] or not ti["nwa_v"]):
            if not di["erasable"]:
                print(
                    "Error: --blank cannot erase %s in %s (only -RW media is erasable)."
                    % (PROFILE_NAMES.get(profile, "0x%04x" % profile), device),
                    file=sys.stderr,
                )
                return 1
            if profile == 0x0043:
                print("[FORMAT_UNIT] Auto-formatting RW disc in %s..." % device)
                scsi_format_unit(fd)
            else:
                print("[BLANK] Auto-erasing RW disc in %s..." % device)
                scsi_blank(fd, blank_type=1)
            di = scsi_read_disc_info(fd)
            ti = scsi_read_track_info(fd, 1)

        if not ti["nwa_v"]:
            if di["erasable"]:
                print(
                    "Error: disc in %s (%s) is not blank; run 'oc-burn blank %s' first or pass --blank."
                    % (device, PROFILE_NAMES.get(profile, "0x%04x" % profile), device),
                    file=sys.stderr,
                )
            else:
                print(
                    "Error: disc in %s (%s) is not writable (ROM or finalized -R)."
                    % (device, PROFILE_NAMES.get(profile, "0x%04x" % profile)),
                    file=sys.stderr,
                )
            print_optical_devices_diagnostic(sys.stderr)
            return 1
        if not ti["blank"] and profile != 0x0043:
            if di["erasable"]:
                print(
                    "Error: disc in %s (%s) is not blank; run 'oc-burn blank %s' first or pass --blank."
                    % (device, PROFILE_NAMES.get(profile, "0x%04x" % profile), device),
                    file=sys.stderr,
                )
                return 1
        if total_sectors > ti["free_blocks"]:
            print(
                "Error: image (%s, %d sectors) exceeds free disc space (%s, %d sectors)."
                % (format_bytes(iso_size), total_sectors, format_bytes(ti["free_blocks"] * SECTOR_SIZE), ti["free_blocks"]),
                file=sys.stderr,
            )
            return 1

        mode_str = "TEST WRITE (dummy)" if test_write else "BURN"
        print("[%s] %s -> %s (%s, %d sectors, %s)" % (
            mode_str, iso_path, device, PROFILE_NAMES.get(profile, "0x%04x" % profile),
            total_sectors, format_bytes(iso_size),
        ))
        scsi_set_write_params(fd, test_write=test_write, write_type=1)

        lba = 0
        with open(iso_path, "rb") as fp:
            while lba < total_sectors:
                chunk_secs = min(CHUNK_SECTORS, total_sectors - lba)
                raw = fp.read(chunk_secs * SECTOR_SIZE)
                if not raw:
                    break
                rem = len(raw) % SECTOR_SIZE
                if rem != 0:
                    raw += b"\x00" * (SECTOR_SIZE - rem)
                scsi_write_10(fd, lba, raw)
                lba += len(raw) // SECTOR_SIZE
                if lba % 512 == 0 or lba >= total_sectors:
                    pct = (lba * 100) // total_sectors
                    print("  written %d / %d sectors (%d%%)" % (lba, total_sectors, pct))

        scsi_sync_cache(fd)
        if finalize and not test_write:
            scsi_close_track_session(fd, 0x01, 1)  # Close track
            scsi_close_track_session(fd, 0x02, 1)  # Close session / finalize -R
            print("Burn complete & session closed. Mount with: mount -t iso9660 %s /mnt" % device)
        elif test_write:
            print("Test write complete (0 bytes written to disc).")
        else:
            print("Write flushed (session left open).")
    finally:
        os.close(fd)
    return 0


def cmd_blank(device, use_format=False):
    fd = open_rw_or_diagnose(device)
    if fd is None:
        return 1
    try:
        vendor, product, _ = scsi_inquiry(fd)
        profile = scsi_get_profile(fd)
        _, _, caps_w = scsi_mode_sense_2a(fd)
        if caps_w == 0:
            print("Error: %s (%s %s) is a read-only optical drive." % (device, vendor, product), file=sys.stderr)
            print_optical_devices_diagnostic(sys.stderr)
            return 1
        if profile == 0x0000:
            print("Error: no disc inserted in %s." % device, file=sys.stderr)
            print_optical_devices_diagnostic(sys.stderr)
            return 1

        if use_format or profile == 0x0043:
            print("[FORMAT_UNIT] Formatting RW disc in %s (%s)..." % (
                device, PROFILE_NAMES.get(profile, "0x%04x" % profile)
            ))
            scsi_format_unit(fd)
        else:
            print("[BLANK] Erasing RW disc in %s (%s)..." % (
                device, PROFILE_NAMES.get(profile, "0x%04x" % profile)
            ))
            scsi_blank(fd, blank_type=1)
        print("Erase complete: disc is now blank.")
    finally:
        os.close(fd)
    return 0


def cmd_close(device, track_only=False):
    fd = open_rw_or_diagnose(device)
    if fd is None:
        return 1
    try:
        vendor, product, _ = scsi_inquiry(fd)
        profile = scsi_get_profile(fd)
        _, _, caps_w = scsi_mode_sense_2a(fd)
        if caps_w == 0:
            print("Error: %s (%s %s) is a read-only optical drive." % (device, vendor, product), file=sys.stderr)
            print_optical_devices_diagnostic(sys.stderr)
            return 1
        if profile == 0x0000:
            print("Error: no disc inserted in %s." % device, file=sys.stderr)
            print_optical_devices_diagnostic(sys.stderr)
            return 1

        scsi_sync_cache(fd)
        scsi_close_track_session(fd, 0x01, 1)
        if not track_only:
            scsi_close_track_session(fd, 0x02, 1)
        print("Close complete.")
    finally:
        os.close(fd)
    return 0


def usage():
    print(__doc__.strip())


def main(argv):
    if len(argv) < 2 or argv[1] in ("-h", "--help"):
        usage()
        return 0
    cmd = argv[1]
    args = argv[2:]
    try:
        if cmd in ("list", "scan"):
            return cmd_list()
        if cmd == "info":
            dev = args[0] if args else detect_default_device(require_burner=False)
            return cmd_info(dev)
        if cmd == "burn":
            test_write = "--test" in args
            finalize = "--no-finalize" not in args
            auto_blank = "--blank" in args
            pos = [a for a in args if not a.startswith("--")]
            if not pos or len(pos) > 2:
                usage()
                return 2
            if len(pos) == 1:
                iso_path = pos[0]
                dev = detect_default_device(require_burner=True)
            else:
                if is_device_path_arg(pos[0]) and not is_device_path_arg(pos[1]):
                    dev, iso_path = pos[0], pos[1]
                else:
                    iso_path, dev = pos[0], pos[1]
            return cmd_burn(iso_path, dev, test_write=test_write, finalize=finalize, auto_blank=auto_blank)
        if cmd == "blank":
            use_format = "--format" in args
            pos = [a for a in args if not a.startswith("--")]
            dev = pos[0] if pos else detect_default_device(require_burner=True)
            return cmd_blank(dev, use_format=use_format)
        if cmd == "close":
            track_only = "--track-only" in args
            pos = [a for a in args if not a.startswith("--")]
            dev = pos[0] if pos else detect_default_device(require_burner=True)
            return cmd_close(dev, track_only=track_only)
        usage()
        return 2
    except ScsiError as err:
        print("Error: %s" % err, file=sys.stderr)
        if (err.sk == 0x02 and err.asc == 0x3A) or (err.sk == 0x07 and err.asc == 0x27) or (err.sk == 0x05 and err.asc == 0x20):
            print_optical_devices_diagnostic(sys.stderr)
        return 1
    except (OSError, RuntimeError) as err:
        print("Error: %s" % err, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
