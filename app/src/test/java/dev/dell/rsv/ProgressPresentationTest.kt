package dev.dell.rsv

import org.junit.Test

class ProgressPresentationTest {
    @Test fun measuredEtaAndManualTailPolicy() = ProgressPresentationCases.main(emptyArray())
    @Test fun backgroundProgressPermitAndProjection() = BackgroundProgressCases.main(emptyArray())
    @Test fun reviewedVoiceWireContract() = WireCases.main(emptyArray())
    @Test fun sequentialQueueAndReconnect() = BatchLifecycleCases.main(emptyArray())
}
