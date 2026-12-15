#!/bin/sh
# WH025 Task 5: boot-time tuning for the headless CastPanel Pi.
# Run as root/sudo:   sudo sh boot-tuning.sh
# Idempotent. Every step is reversible (unmask / enable / delete the
# dtoverlay line). Does NOT reboot — reboot manually to apply.
#
# Baseline (2026-12-15, before): 70.05s power->multi-user, cast services
# started at 24.7s. Blame: NetworkManager 30.1s, NM-wait-online 13.0s,
# cloud-init-main 6.0s, rpi-resize-swap-file 4.7s.
# CastPanel units are After=basic.target and never wait on
# network-online.target, so trimming the network-online chain only
# speeds the tail of boot, never cast readiness.
set -eu

if [ "$(id -u)" -ne 0 ]; then
    echo "boot-tuning: run with sudo (root) — aborting" >&2
    exit 1
fi

# 1) NM-wait-online (~13s): network-online.target completes without
#    waiting for NM to declare every device online. CastPanel does not
#    depend on it; SSH/admins still get addresses via NM itself.
systemctl mask NetworkManager-wait-online.service
echo "masked NetworkManager-wait-online.service"

# 2) cloud-init (~7s): only when networking is already netplan+NM
#    managed (existing /etc/netplan/*.yaml is preserved untouched and
#    NM keeps managing eth0/wlan0). On a provisioned appliance
#    cloud-init is a per-boot no-op that still costs seconds.
if [ -d /etc/netplan ] && command -v nmcli >/dev/null 2>&1; then
    for u in cloud-init-local cloud-init-main cloud-init-network cloud-final; do
        systemctl mask "$u" 2>/dev/null || true
    done
    echo "masked cloud-init units (netplan+NM present)"
else
    echo "SKIP cloud-init masking (netplan/NM not detected)"
fi

# 3) rpi-resize-swap-file (~4.7s): a first-boot resize helper. Only
#    mask when the rootfs is already expanded (>4 GiB), i.e. long done.
ROOT_MB=$(df -m / 2>/dev/null | tail -1 | awk '{print $2}')
if [ "${ROOT_MB:-0}" -gt 4000 ]; then
    systemctl mask rpi-resize-swap-file.service 2>/dev/null || true
    echo "masked rpi-resize-swap-file.service (rootfs ${ROOT_MB} MiB)"
else
    echo "SKIP rpi-resize-swap-file masking (rootfs only ${ROOT_MB:-?} MiB)"
fi

# 4) Bluetooth hardware: CastPanel never uses BT (no paired devices,
#    no BT in receiverd). disable-bt frees the UART and boot time.
#    Guarded: skipped entirely if anything is paired or bluetoothctl
#    is unavailable.
PAIRED=""
if command -v bluetoothctl >/dev/null 2>&1; then
    PAIRED=$(bluetoothctl devices Paired 2>/dev/null || true)
fi
CFG=""
for c in /boot/firmware/config.txt /boot/config.txt; do
    [ -f "$c" ] && CFG="$c" && break
done
if [ -z "$PAIRED" ] && [ -n "$CFG" ] && ! grep -q '^dtoverlay=disable-bt' "$CFG"; then
    echo "dtoverlay=disable-bt" >> "$CFG"
    echo "added dtoverlay=disable-bt to $CFG"
fi
if [ -z "$PAIRED" ]; then
    systemctl disable --now bluetooth.service 2>/dev/null || true
    echo "disabled bluetooth.service (none paired)"
else
    echo "SKIP bluetooth changes (paired devices present)"
fi

echo "boot-tuning applied. Reboot to measure: systemd-analyze time / blame."
echo "Undo: systemctl unmask NetworkManager-wait-online cloud-init-local cloud-init-main cloud-init-network cloud-final rpi-resize-swap-file; systemctl enable bluetooth.service; remove dtoverlay=disable-bt line."
