package com.myiot.contracts.payload;

/** 값 품질. Sparkplug quality 속성 값과 대응한다(192=GOOD, 64=UNCERTAIN, 0=BAD). */
public enum Quality {
    GOOD(192), UNCERTAIN(64), BAD(0);

    public final int sparkplugCode;

    Quality(int code) { this.sparkplugCode = code; }

    public static Quality fromSparkplug(int code) {
        if (code >= 192) return GOOD;
        if (code >= 64) return UNCERTAIN;
        return BAD;
    }
}
