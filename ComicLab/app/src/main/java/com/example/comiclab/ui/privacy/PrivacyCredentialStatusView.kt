package com.example.comiclab.ui.privacy

import android.content.Context
import android.text.StaticLayout
import android.util.AttributeSet
import android.widget.TextView
import com.example.comiclab.R

internal class PrivacyCredentialStatusView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextView(context, attrs) {
    var reserveForPattern = false

    private val patternMessages by lazy {
        listOf(
            context.getText(R.string.privacy_checking),
            context.getText(R.string.privacy_pattern_length),
            context.getText(R.string.privacy_pattern_mismatch),
            context.getText(R.string.privacy_wrong_credential),
            context.getText(R.string.privacy_invalid_credential),
            context.getText(R.string.privacy_credentials_changed),
            context.getText(R.string.privacy_credentials_write_failed),
            context.getString(R.string.privacy_cooldown, 30)
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val textWidth = measuredWidth - compoundPaddingLeft - compoundPaddingRight
        if (!reserveForPattern || textWidth <= 0) return

        val messageHeight = patternMessages.maxOf { message ->
            StaticLayout.Builder.obtain(message, 0, message.length, paint, textWidth)
                .setIncludePad(includeFontPadding)
                .setLineSpacing(lineSpacingExtra, lineSpacingMultiplier)
                .setUseLineSpacingFromFallbacks(isFallbackLineSpacing)
                .setBreakStrategy(breakStrategy)
                .setHyphenationFrequency(hyphenationFrequency)
                .build()
                .height
        }
        val reservedHeight = messageHeight + compoundPaddingTop + compoundPaddingBottom
        setMeasuredDimension(
            measuredWidthAndState,
            resolveSizeAndState(maxOf(measuredHeight, reservedHeight), heightMeasureSpec, measuredHeightAndState)
        )
    }
}
