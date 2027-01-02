-- Proxmox VE and KVM/libvirt join VMware. For KVM the recorded fingerprint is the SSH host key's.

ALTER TABLE platform.hypervisor_source DROP CONSTRAINT IF EXISTS chk_hyper_kind;
ALTER TABLE platform.hypervisor_source
    ADD CONSTRAINT chk_hyper_kind CHECK (kind IN ('VMWARE', 'PROXMOX', 'KVM'));
