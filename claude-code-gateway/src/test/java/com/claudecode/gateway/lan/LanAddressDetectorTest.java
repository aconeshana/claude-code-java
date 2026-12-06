package com.claudecode.gateway.lan;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.util.List;
import org.junit.jupiter.api.Test;

class LanAddressDetectorTest {

    @Test
    void smartAddressDetectionFiltersFakeIpAndOrdersLanMdnsTailscale() throws Exception {
        List<InetAddress> addrs = List.of(
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("169.254.10.20"),
            InetAddress.getByName("198.18.0.1"),
            InetAddress.getByName("198.19.255.2"),
            InetAddress.getByName("8.8.4.4"),
            InetAddress.getByName("100.101.102.103"),
            InetAddress.getByName("192.168.31.50")
        );

        List<LanAddressDetector.DetectedEndpoint> endpoints =
            LanAddressDetector.classifyAddresses(addrs, "MacBook-Pro.local.", true, 19845);

        assertThat(endpoints).extracting(LanAddressDetector.DetectedEndpoint::kind)
            .containsExactly("lan", "mdns", "tailscale", "public");
        assertThat(endpoints).extracting(LanAddressDetector.DetectedEndpoint::url)
            .containsExactly(
                "http://192.168.31.50:19845",
                "http://macbook-pro.local:19845",
                "http://100.101.102.103:19845",
                "http://8.8.4.4:19845");
    }
}
