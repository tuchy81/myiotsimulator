package com.myiot.contracts.cmdlink;

import com.myiot.contracts.Yaml;
import com.myiot.contracts.driver.DriverManifestValidator;
import java.util.ArrayList;
import java.util.List;

/** cmdlink.yaml 검사 (계약 2.0). C15(Go)·bundlectl도 같은 규칙을 쓴다. */
public final class CommandLinkManifestValidator {
    private CommandLinkManifestValidator() {}

    public static CommandLinkManifest parse(String yaml) {
        CommandLinkManifest m = Yaml.read(yaml, CommandLinkManifest.class);
        Boolean nat = nativeFlag(yaml);
        return nat == null ? m : new CommandLinkManifest(m.apiVersion(), m.kind(), m.name(), m.version(), m.spiVersion(),
                m.minCmdVer(), m.maker(), m.egress(), nat, m.review());
    }

    private static Boolean nativeFlag(String yaml) {
        try {
            var n = Yaml.MAPPER.readTree(yaml);
            return n != null && n.has("native") ? n.get("native").asBoolean() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** cmdVer: 번들이 고정한 cmd(C04) 이미지 버전 (null이면 minCmdVer 검사 생략). */
    public static List<String> validate(CommandLinkManifest m, String expectedName, String cmdVer) {
        List<String> e = new ArrayList<>();
        if (m == null) return List.of("empty cmdlink.yaml");
        if (!CommandLinkManifest.API_VERSION.equals(m.apiVersion())) e.add("apiVersion must be " + CommandLinkManifest.API_VERSION);
        if (!CommandLinkManifest.KIND.equals(m.kind())) e.add("kind must be " + CommandLinkManifest.KIND);
        DriverManifestValidator.common(e, m.name(), expectedName, m.version(), m.egress(), m.nativeLibs());
        if (!CommandLinkManifest.SPI_VERSION.equals(m.spiVersion())) e.add("spiVersion " + m.spiVersion() + " not supported (want " + CommandLinkManifest.SPI_VERSION + ")");
        if (m.minCmdVer() != null && cmdVer != null && DriverManifestValidator.compareSemver(cmdVer, m.minCmdVer()) < 0)
            e.add("minCmdVer " + m.minCmdVer() + " > cmd " + cmdVer);
        if (m.review() == null || m.review().id() == null || m.review().id().isBlank()) e.add("review.id required");
        else if (m.review().reviewers() == null || m.review().reviewers() < CommandLinkManifest.MIN_REVIEWERS)
            e.add("review.reviewers must be >= " + CommandLinkManifest.MIN_REVIEWERS + " for a command link");
        return e;
    }
}
