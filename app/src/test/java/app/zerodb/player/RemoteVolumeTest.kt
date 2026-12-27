package app.zerodb.player

import org.junit.Assert.*
import org.junit.Test

class RemoteVolumeTest {
    private class Phone(override var index: Int, var allowed: Boolean = true, override val min: Int = 0,
                        override val max: Int = 160) : PhoneVolume {
        override fun set(index: Int) { if (allowed) this.index = index }
        override fun gain(from: Int, to: Int) = to.toFloat() / from
    }

    private var gain = 1f
    private fun volume(phone: Phone) = RemoteVolume(phone) { gain = it }

    @Test fun phoneVolumeIsSetWhileAndroidAllows() {
        val phone = Phone(20)
        val volume = volume(phone)
        assertEquals(.13f, volume.value)
        for ((asked, index) in listOf(.05f to 8, .5f to 80, 0f to 0, 1f to 160)) {
            volume.set(asked)
            assertEquals(index, phone.index)
            assertEquals(asked, volume.value)
            assertEquals(1f, gain)
        }
    }

    @Test fun refusedVolumeIsMadeByThePlayer() {
        val phone = Phone(20, allowed = false)
        val volume = volume(phone)
        volume.set(.05f)
        assertEquals(20, phone.index)
        assertEquals("the number must not jump back", .05f, volume.value)
        assertEquals(.4f, gain)
        volume.set(.1f)
        assertEquals(.1f, volume.value)
        assertEquals(.8f, gain)
        volume.set(0f)
        assertEquals(0f, volume.value)
        assertEquals(0f, gain)
    }

    @Test fun refusedVolumeIsNeverLouderThanThePhone() {
        val volume = volume(Phone(20, allowed = false))
        volume.set(.05f)
        volume.set(.8f)
        assertEquals("what is really heard", .13f, volume.value)
        assertEquals(1f, gain)
    }

    @Test fun phoneTakesOverOnceItIsAllowed() {
        val phone = Phone(20, allowed = false)
        val volume = volume(phone)
        volume.set(.05f)
        volume.settle()
        assertEquals("still refused", .4f, gain)
        phone.allowed = true
        volume.settle()
        assertEquals(8, phone.index)
        assertEquals(.05f, volume.value)
        assertEquals(1f, gain)
        phone.index = 40
        volume.systemChanged()
        volume.settle()
        assertEquals("nothing to take over", 40, phone.index)
    }

    @Test fun buttonsOfThePhoneAlwaysChangeWhatIsHeard() {
        val phone = Phone(40, allowed = false)
        val volume = volume(phone)
        volume.set(.1f)
        phone.index = 20
        volume.systemChanged()
        assertEquals("quieter stays quieter", .05f, volume.value)
        assertEquals(.4f, gain)
        volume.systemChanged()
        assertEquals("the same volume again", .05f, volume.value)
        phone.index = 30
        volume.systemChanged()
        assertEquals(.19f, volume.value)
        assertEquals(1f, gain)
    }

    @Test fun quietDoesNotBecomeSilenceByRounding() {
        val phone = Phone(100, allowed = false)
        val volume = volume(phone)
        volume.set(.01f)
        phone.index = 10
        volume.systemChanged()
        assertEquals(.1f, gain)
        phone.index = 1
        volume.systemChanged()
        assertEquals("the phone is as quiet itself", 1f, gain)
    }

    @Test fun silenceOfThePhoneIsSilence() {
        val phone = Phone(20, allowed = false)
        val volume = volume(phone)
        volume.set(.05f)
        phone.index = 0
        volume.systemChanged()
        assertEquals(0f, volume.value)
        phone.index = 20
        volume.systemChanged()
        assertEquals(.13f, volume.value)
        assertEquals(1f, gain)
    }

    @Test fun lowestStepAboveZeroCounts() {
        val phone = Phone(6, allowed = false, min = 1, max = 11)
        val volume = volume(phone)
        assertEquals(.5f, volume.value)
        volume.set(0f)
        assertEquals(0f, volume.value)
        assertEquals(0f, gain)
        assertEquals("a phone without steps", 1f, volume(Phone(0, max = 0)).value)
    }

    @Test fun newPlayerStartsAtThePhoneVolume() {
        val volume = volume(Phone(20, allowed = false))
        volume.set(.05f)
        volume.reset()
        assertEquals(.13f, volume.value)
        assertEquals(1f, gain)
    }
}
