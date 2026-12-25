package com.github.unidbg.arm.backend;

public interface EventMemHook extends Detachable {

    enum UnmappedType {
        Read,
        Write,
        Fetch,
        ReadProtected,
        WriteProtected,
        FetchProtected;

        public boolean isProtectionViolation() { return this == ReadProtected || this == WriteProtected || this == FetchProtected; }
        public String engineError() {
            switch (this) {
                case Read: return "UC_ERR_READ_UNMAPPED";
                case Write: return "UC_ERR_WRITE_UNMAPPED";
                case Fetch: return "UC_ERR_FETCH_UNMAPPED";
                case ReadProtected: return "UC_ERR_READ_PROT";
                case WriteProtected: return "UC_ERR_WRITE_PROT";
                default: return "UC_ERR_FETCH_PROT";
            }
        }
    }

    boolean hook(Backend backend, long address, int size, long value, Object user, UnmappedType unmappedType);

}
