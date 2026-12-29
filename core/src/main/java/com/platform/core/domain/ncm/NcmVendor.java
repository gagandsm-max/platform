package com.platform.core.domain.ncm;

import com.platform.core.domain.DomainException;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Vendor ids. The Sensor holds the command for each id; Core never sends command text.
 * Volatile lines are timestamps the device rewrites on every read; they are dropped before storing.
 */
public enum NcmVendor {
    CISCO_IOS("cisco_ios", "^(Building configuration|Current configuration :|! Last configuration change"
            + "|! NVRAM config last updated|! No configuration change since|ntp clock-period).*"),
    CISCO_NXOS("cisco_nxos", "^(!Command:|!Running configuration last done at:|!Time:).*"),
    ARISTA_EOS("arista_eos", "^(! Command:|! Startup-config last modified).*"),
    JUNIPER_JUNOS("juniper_junos", "^(## Last changed|## Last commit).*"),
    FORTINET_FORTIOS("fortinet_fortios", "^#conf_file_ver=.*"),
    LINUX("linux", null);

    private final String id;
    private final Pattern volatileLine;

    NcmVendor(String id, String volatileLine) {
        this.id = id;
        this.volatileLine = volatileLine == null ? null : Pattern.compile(volatileLine);
    }

    public String id() {
        return id;
    }

    public static NcmVendor fromId(String id) {
        for (NcmVendor vendor : values()) {
            if (vendor.id.equals(id)) {
                return vendor;
            }
        }
        throw new DomainException("VALIDATION_FAILED", "Unsupported vendor");
    }

    /** Unix line ends, no trailing blanks, no volatile lines, one final newline. */
    public String normalise(String raw) {
        List<String> lines = raw.lines()
                .map(String::stripTrailing)
                .filter(line -> volatileLine == null || !volatileLine.matcher(line).matches())
                .toList();
        int end = lines.size();
        while (end > 0 && lines.get(end - 1).isEmpty()) {
            end--;
        }
        return end == 0 ? "" : String.join("\n", lines.subList(0, end)) + "\n";
    }
}
