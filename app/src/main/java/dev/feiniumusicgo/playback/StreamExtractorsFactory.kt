@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package dev.feiniumusicgo.playback

import android.net.Uri
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.mp3.Mp3Extractor
import dev.feiniumusicgo.data.StreamQuality

// A converted stream is not assigned an original-file byte seek map, even if its container has one.
class StreamExtractorsFactory : ExtractorsFactory {
    private val defaults = DefaultExtractorsFactory()
    override fun createExtractors(): Array<Extractor> = defaults.createExtractors()
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> {
        val extractors = defaults.createExtractors(uri, responseHeaders)
        if (StreamQuality.fromKey(uri.getQueryParameter("quality").orEmpty()) == StreamQuality.RAW) return extractors
        return extractors.map { delegate ->
            if (delegate is Mp3Extractor) delegate.disableSeeking()
            object : Extractor {
                override fun sniff(input: ExtractorInput) = delegate.sniff(input)
                override fun init(output: ExtractorOutput) {
                    delegate.init(object : ExtractorOutput {
                        override fun track(id: Int, type: Int) = output.track(id, type)
                        override fun endTracks() = output.endTracks()
                        override fun seekMap(seekMap: SeekMap) = output.seekMap(SeekMap.Unseekable(seekMap.durationUs))
                    })
                }
                override fun read(input: ExtractorInput, seekPosition: PositionHolder) = delegate.read(input, seekPosition)
                override fun seek(position: Long, timeUs: Long) = delegate.seek(position, timeUs)
                override fun release() = delegate.release()
            }
        }.toTypedArray()
    }
}
