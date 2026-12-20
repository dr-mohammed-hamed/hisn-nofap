package io.github.rhythmache.spake2

import io.github.rhythmache.spake2.internal.Spake2Constants
import io.github.rhythmache.spake2.internal.field.GeOps
import io.github.rhythmache.spake2.internal.field.GeP2
import io.github.rhythmache.spake2.internal.field.GeP3
import io.github.rhythmache.spake2.internal.field.ScalarOps
import org.junit.Test
import java.security.MessageDigest

class Spake2CtxTest {
    private val aliceName = "alice".toByteArray(Charsets.UTF_8) + byteArrayOf(0)
    private val bobName = "bob".toByteArray(Charsets.UTF_8) + byteArrayOf(0)

    @Test
    fun testAliceAndBobDeriveSameKeyWithMatchingPassword() {
        val password = "123456".toByteArray(Charsets.UTF_8)

        val alice =
            Spake2Ctx(
                role = Spake2Role.ALICE,
                myName = aliceName,
                theirName = bobName,
            )
        val bob =
            Spake2Ctx(
                role = Spake2Role.BOB,
                myName = bobName,
                theirName = aliceName,
            )

        val aliceMsg = alice.generateMessage(password)
        val bobMsg = bob.generateMessage(password)

        assertEquals(32, aliceMsg.size)
        assertEquals(32, bobMsg.size)

        val aliceKey = alice.processMessage(bobMsg)
        val bobKey = bob.processMessage(aliceMsg)

        assertEquals(64, aliceKey.size)
        assertEquals(64, bobKey.size)
        assertContentEquals(aliceKey, bobKey)
    }

    @Test
    fun testMismatchedPasswordProducesDifferentKeys() {
        val alice =
            Spake2Ctx(
                role = Spake2Role.ALICE,
                myName = aliceName,
                theirName = bobName,
            )
        val bob =
            Spake2Ctx(
                role = Spake2Role.BOB,
                myName = bobName,
                theirName = aliceName,
            )

        val aliceMsg = alice.generateMessage("111111".toByteArray())
        val bobMsg = bob.generateMessage("222222".toByteArray())

        val aliceKey = alice.processMessage(bobMsg)
        val bobKey = bob.processMessage(aliceMsg)

        assert(!aliceKey.contentEquals(bobKey))
    }

    @Test
    fun testCannotGenerateMessageTwice() {
        val ctx =
            Spake2Ctx(
                role = Spake2Role.ALICE,
                myName = aliceName,
                theirName = bobName,
            )
        ctx.generateMessage("123456".toByteArray())
        assertFailsWith<IllegalStateException> {
            ctx.generateMessage("123456".toByteArray())
        }
    }

    @Test
    fun testCannotProcessMessageBeforeGenerating() {
        val ctx =
            Spake2Ctx(
                role = Spake2Role.ALICE,
                myName = aliceName,
                theirName = bobName,
            )
        assertFailsWith<IllegalStateException> {
            ctx.processMessage(ByteArray(32))
        }
    }

    @Test
    fun testRejectsNonCanonicalPeerPointAndEntersTerminalFailedState() {
        val password = "123456".toByteArray(Charsets.UTF_8)
        val alice = Spake2Ctx(Spake2Role.ALICE, aliceName, bobName)
        val bob = Spake2Ctx(Spake2Role.BOB, bobName, aliceName)

        alice.generateMessage(password)
        val validBobMsg = bob.generateMessage(password)

        // Non-canonical sign bit on identity point (x=0, y=1, signBit=1)
        val nonCanonicalSignBit = ByteArray(32).apply {
            this[0] = 1
            this[31] = 0x80.toByte()
        }
        assertFailsWith<IllegalArgumentException> {
            alice.processMessage(nonCanonicalSignBit)
        }

        // Context must now be in terminal FAILED state and cannot be reused with zeroed scalars
        assertFailsWith<IllegalStateException> {
            alice.processMessage(validBobMsg)
        }

        // Non-canonical y >= p encoding (y = p + 1 = 2^255 - 18) must also be rejected
        val alice2 = Spake2Ctx(Spake2Role.ALICE, aliceName, bobName)
        alice2.generateMessage(password)
        val nonCanonicalYGeP = ByteArray(32) { 0xFF.toByte() }.apply {
            this[0] = 0xEE.toByte()
            this[31] = 0x7F.toByte()
        }
        assertFailsWith<IllegalArgumentException> {
            alice2.processMessage(nonCanonicalYGeP)
        }
    }

    @Test
    fun testRejectsEd25519IdentitySharedPoint() {
        val password = "123456".toByteArray(Charsets.UTF_8)
        val alice = Spake2Ctx(Spake2Role.ALICE, aliceName, bobName)
        alice.generateMessage(password)

        // Craft theirMsg = password_scalar * N so Q = theirPStar - peersMask = identity (0, 1)
        // and dhShared = myPrivate * Q = Ed25519 identity (01 00 ... 00)
        val pwHash = MessageDigest.getInstance("SHA-512").digest(password)
        val reducedPw = ByteArray(32)
        ScalarOps.scReduce(reducedPw, pwHash)
        val fixedPw = ByteArray(32)
        ScalarOps.applyPasswordScalarCofactorHack(fixedPw, reducedPw)

        val nPoint = GeP3()
        assertTrue(GeOps.geFromBytesVartime(nPoint, Spake2Constants.N_ENCODED))
        val maskP2 = GeP2()
        GeOps.geScalarmult(maskP2, fixedPw, nPoint)
        val peersMaskMsg = ByteArray(32)
        GeOps.geToBytes(peersMaskMsg, maskP2)

        assertFailsWith<IllegalArgumentException> {
            alice.processMessage(peersMaskMsg)
        }
        // Failed context must not be reusable
        assertFailsWith<IllegalStateException> {
            alice.processMessage(peersMaskMsg)
        }
    }
}
