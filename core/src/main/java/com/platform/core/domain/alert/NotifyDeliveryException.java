package com.platform.core.domain.alert;

/** Delivery failure with a stable code and no secret or destination text. */
public class NotifyDeliveryException extends RuntimeException {

    private final String code;

    public NotifyDeliveryException(String code) {
        super(code);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
