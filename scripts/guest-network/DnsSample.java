// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Base64;

/** Fixed wire sample from RFC 8484 section 4.1.1, www.example.com IN A.
 * Only match this question and report RCODE. Android DnsResolver handles actual resolution. */
final class DnsSample {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int HEADER = 12;

    static byte[] question() {
        byte[] message = Base64.getUrlDecoder().decode("AAABAAABAAAAAAAAA3d3dwdleGFtcGxlA2NvbQAAAQAB");
        ByteBuffer.wrap(message).putShort((short) RANDOM.nextInt(65536));
        return message;
    }

    static int responseCode(byte[] query, byte[] reply, int length) {
        if (length < query.length || length > reply.length) return -1;
        ByteBuffer header = ByteBuffer.wrap(reply);
        int flags = header.getShort(2) & 0xffff;
        // Same ID, standard answer, not truncated, one matching question.
        if (header.getShort(0) != ByteBuffer.wrap(query).getShort(0) ||
                (flags & 0xfa00) != 0x8000 || header.getShort(4) != 1 ||
                !ByteBuffer.wrap(query, HEADER, query.length - HEADER)
                        .equals(ByteBuffer.wrap(reply, HEADER, query.length - HEADER))) return -1;
        return flags & 15;
    }
}
