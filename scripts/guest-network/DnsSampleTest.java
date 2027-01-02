// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.guestnetwork;

/** Offline fixtures only. This class is never packaged in the Guest APK. */
public final class DnsSampleTest {
    private static void expect(int value, byte[] question, byte[] reply, int size) {
        if (DnsSample.responseCode(question, reply, size) != value) throw new AssertionError("DNS reply");
    }

    public static void main(String[] args) {
        byte[] question = DnsSample.question();
        byte[] reply = question.clone();
        expect(-1, question, reply, reply.length);
        reply[2] = (byte) 0x81;
        reply[3] = (byte) 0x80;
        expect(0, question, reply, reply.length);
        reply[3] = (byte) 0x83;
        expect(3, question, reply, reply.length);
        expect(-1, question, reply, reply.length - 1);
        expect(-1, question, reply, reply.length + 1);
        for (int index : new int[]{0, 1, 5, 13, reply.length - 1}) {
            byte[] wrong = reply.clone();
            wrong[index] ^= 1;
            expect(-1, question, wrong, wrong.length);
        }
        byte[] opcode = reply.clone();
        opcode[2] = (byte) 0x89;
        expect(-1, question, opcode, opcode.length);
        byte[] authoritative = reply.clone();
        authoritative[2] = (byte) 0x85;
        expect(3, question, authoritative, authoritative.length);
        reply[2] |= 2;
        expect(-1, question, reply, reply.length);
        System.out.println("DNS reply fixtures passed offline");
    }
}
