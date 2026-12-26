package jav.brain

class ProxyBlockTest {
    @kotlin.test.Test fun parsesThePairingBlock() {
        val b = "Add this device to the proxy's device list (cap.conf):\n[A0841223-C22E-4620-9E10-73C45DB472E9]\nname=Test PC\nkey=rfHnh2CREskWL\n# optional\n# port=0\n"
        kotlin.test.assertEquals(Triple("a0841223-c22e-4620-9e10-73c45db472e9", "Test PC", "rfHnh2CREskWL"), ProxyAdmin.parseBlock(b))
        kotlin.test.assertEquals(null, ProxyAdmin.parseBlock("name=x\nkey=y"))
        kotlin.test.assertEquals(null, ProxyAdmin.parseBlock("[a0841223-c22e-4620-9e10-73c45db472e9]\nname=x"))
    }
}
