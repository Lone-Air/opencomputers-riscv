CLANG ?= clang
PYTHON ?= python3
LINKER := ../tools/rv64link.py
CFLAGS := --target=riscv64-unknown-elf -march=rv64imac_zicsr -mabi=lp64 -mcmodel=medany -Oz -mno-relax -ffreestanding -nostdlib -fno-builtin -Wall -Wextra

BIOS_OUT := ../src/main/resources/assets/ocriscv/roms/riscv_bios.bin
KERNEL_OUT := ../src/main/resources/assets/ocriscv/loot/riscos/boot/kernel.bin

all: $(BIOS_OUT) $(KERNEL_OUT)

$(BIOS_OUT): bios/bios.c common/oc_sdk.h $(LINKER)
	mkdir -p $(dir $@)
	$(CLANG) $(CFLAGS) -c bios/bios.c -o /tmp/oc_bios.o
	$(PYTHON) $(LINKER) /tmp/oc_bios.o --base 0x80000000 --entry _start --bin $@

$(KERNEL_OUT): riscos/kernel.c common/oc_sdk.h $(LINKER)
	mkdir -p $(dir $@)
	$(CLANG) $(CFLAGS) -c riscos/kernel.c -o /tmp/oc_kernel.o
	$(PYTHON) $(LINKER) /tmp/oc_kernel.o --base 0x80004000 --entry _start --bin $@

clean:
	rm -f /tmp/oc_bios.o /tmp/oc_kernel.o
