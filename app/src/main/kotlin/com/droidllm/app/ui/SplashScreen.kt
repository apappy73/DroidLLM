package com.droidllm.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droidllm.app.R

/**
 * The launch screen: the designer's transparent mark on the app's deep-navy canvas, the wordmark and
 * the tagline, with a single **Get started** action pinned to the bottom. Nothing advances on its
 * own — the host keeps this visible until the user taps through (`MainActivity`).
 *
 * When [requireAcceptance] is set (the `LICENSE_GATE` build flag, and the user has not accepted yet),
 * a checkbox row is shown above the button and the button stays disabled until it is ticked; the two
 * model hubs' names are links to their licensing terms.
 */
@Composable
fun SplashScreen(
    requireAcceptance: Boolean,
    onGetStarted: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var accepted by rememberSaveable { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SplashBackground),
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.splash_logo),
                contentDescription = null,
                modifier = Modifier.size(212.dp),
            )
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Text(
                    text = "DroidLLM",
                    color = SplashInk,
                    fontSize = 32.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.5.sp,
                )
                Text(
                    text = "LOCAL AI MODEL HUB",
                    color = SplashAccent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 3.sp,
                )
            }
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 32.dp, end = 32.dp, top = 44.dp, bottom = 44.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (requireAcceptance) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) {
                    Checkbox(
                        checked = accepted,
                        onCheckedChange = { accepted = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = SplashAccent,
                            uncheckedColor = SplashInk,
                            checkmarkColor = SplashBackground,
                        ),
                    )
                    Text(
                        text = consentText(uriHandler::openUri),
                        color = SplashInk,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
            Button(
                onClick = onGetStarted,
                enabled = !requireAcceptance || accepted,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(26.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SplashAccent,
                    contentColor = SplashBackground,
                ),
            ) {
                Text(
                    text = "GET STARTED",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 2.sp,
                )
            }
        }
    }
}

/** The acceptance sentence, with each hub's name linking to its licensing terms. */
private fun consentText(openUrl: (String) -> Unit): AnnotatedString = buildAnnotatedString {
    append("I have read and accept the ")
    withLink(LinkAnnotation.Url(HF_TERMS_URL, linkInteractionListener = { openUrl(HF_TERMS_URL) })) {
        withStyle(SpanStyle(color = SplashAccent, fontWeight = FontWeight.Medium)) {
            append("Hugging Face")
        }
    }
    append(" and ")
    withLink(LinkAnnotation.Url(MODELSCOPE_TERMS_URL, linkInteractionListener = { openUrl(MODELSCOPE_TERMS_URL) })) {
        withStyle(SpanStyle(color = SplashAccent, fontWeight = FontWeight.Medium)) {
            append("ModelScope")
        }
    }
    append(" licensing terms.")
}

private const val HF_TERMS_URL = "https://huggingface.co/terms-of-service"
private const val MODELSCOPE_TERMS_URL = "https://modelscope.ai/protocol/Terms-and-Condition"

private val SplashBackground = Color(0xFF0A1020)
private val SplashInk = Color(0xFFEAF1FA)
private val SplashAccent = Color(0xFF6CBDF5)
