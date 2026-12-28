package com.mustayot.recall.pronunciation

/** 假的 TTS 引擎：能把「setVoice 成功但回读不一致」「回调 id 不符」「超时无回调」都精确复现出来。 */
class FakeTtsEngine(
    var voicesList: List<TtsVoiceSnapshot> = listOf(usVoice("en-us-x-sfg#male_2")),
    var initResult: TtsInitResult = TtsInitResult.Success("fake-engine"),
    var acceptSetVoice: (String) -> Boolean = { true },
    /** 回读结果；默认「请求什么就回读什么」。改成固定返回值即可模拟引擎不认账。 */
    var readBack: (String) -> TtsVoiceSnapshot? = { name -> voicesList.firstOrNull { it.name == name } },
) : TtsEngineApi {

    val setVoiceCalls = mutableListOf<String>()
    val speakCalls = mutableListOf<String>()
    var initialiseCount = 0
    var stopCount = 0
    var shutDownCount = 0
    var lastSpokenId: String? = null

    private var current: TtsVoiceSnapshot? = voicesList.firstOrNull()
    private var listener: TtsProgressListener? = null

    /** 每次 speak 之后做什么。默认「立刻正确回调 onDone」。 */
    var speakBehaviour: (String) -> Unit = { id -> listener?.onDone(id) }

    override suspend fun initialise(): TtsInitResult {
        initialiseCount++
        return initResult
    }

    override fun voices(): List<TtsVoiceSnapshot> = voicesList

    override fun setVoice(voiceName: String): Boolean {
        setVoiceCalls += voiceName
        if (!acceptSetVoice(voiceName)) return false
        current = readBack(voiceName)
        return true
    }

    override fun currentVoice(): TtsVoiceSnapshot? = current

    override fun isLanguageAvailable(localeTag: String): Boolean = true

    override fun setProgressListener(listener: TtsProgressListener) {
        this.listener = listener
    }

    override fun speak(text: String, utteranceId: String): Int {
        speakCalls += utteranceId
        lastSpokenId = utteranceId
        speakBehaviour(utteranceId)
        return 0
    }

    override fun stop() {
        stopCount++
        lastSpokenId?.let { id -> listener?.onStop(id) }
    }

    override fun shutdown() {
        shutDownCount++
    }

    /** 测试里手动制造回调（可以故意用错的 id）。 */
    fun emitDone(utteranceId: String) {
        listener?.onDone(utteranceId)
    }

    fun emitError(utteranceId: String, errorCode: Int?) {
        listener?.onError(utteranceId, errorCode, null)
    }

    companion object {
        fun usVoice(name: String, quality: Int = 400, latency: Int = 300, requiresNetwork: Boolean = false) =
            TtsVoiceSnapshot(
                name = name,
                localeTag = "en-US",
                requiresNetwork = requiresNetwork,
                quality = quality,
                latency = latency,
            )

        fun gbVoice(name: String = "en-gb-x-gb#male_1") = TtsVoiceSnapshot(
            name = name,
            localeTag = "en-GB",
            requiresNetwork = false,
            quality = 500,
            latency = 200,
        )
    }
}
