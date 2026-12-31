package com.myiot.contracts.cmdlink;

import com.myiot.contracts.driver.DriverManifest;
import java.util.List;

/** 명령 링크 팩의 cmdlink.yaml (계약 2.0, B16-4). 서명은 드라이버 서명 키(D-7), 경계는 kind·저장소·review.reviewers ≥ 2. */
public record CommandLinkManifest(String apiVersion, String kind, String name, String version, String spiVersion,
                                  String minCmdVer, String maker, List<DriverManifest.Egress> egress, Boolean nativeLibs,
                                  DriverManifest.Review review) {
    public static final String API_VERSION = "iiot/v2";
    public static final String KIND = "EdgeCommandLink";
    public static final String SPI_VERSION = "1";
    public static final int MIN_REVIEWERS = 2;
}
