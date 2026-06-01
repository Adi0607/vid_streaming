package com.vidstream.api.model;

public enum VideoStatus {
    PENDING,
    PROCESSING,
    READY,
    FAILED,
    DEAD       // exhausted all retries — message is in the DLQ
}
