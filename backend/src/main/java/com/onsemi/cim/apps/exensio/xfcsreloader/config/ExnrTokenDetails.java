package com.onsemi.cim.apps.exensio.xfcsreloader.config;

import java.util.List;

/** Immutable authorization data copied from a signature-validated EXNR access token. */
public record ExnrTokenDetails(List<String> roles, List<String> sites) {
    public ExnrTokenDetails {
        roles = roles == null ? List.of() : List.copyOf(roles);
        sites = sites == null ? List.of() : List.copyOf(sites);
    }
}
