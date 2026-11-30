package com.peoplemind.ai.identity;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**: failed-login audit stores only a truncated client network, never the full address. */
class AuthServiceNetworkPrefixTest {

    @Test
    void truncatesIpv4AndIpv6AndRejectsGarbage() {
        assertThat(AuthService.networkPrefix("203.0.113.57")).isEqualTo("203.0.113.0/24");
        assertThat(AuthService.networkPrefix("2001:db8:abcd:12::1")).isEqualTo("2001:db8:abcd::/48");
        assertThat(AuthService.networkPrefix(null)).isEqualTo("unknown");
        assertThat(AuthService.networkPrefix("not-an-ip")).isEqualTo("unknown");
    }
}
