package ai.antigem.ui.onboarding

import ai.antigem.i18n.L
import ai.antigem.theme.ClaudeTerracotta
import ai.antigem.theme.QuotaGreen
import ai.antigem.theme.QuotaRed
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.GppBad
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

private const val SAFETY_GUIDE_URL = "https://github.com/antigem/antigem/blob/standalone/docs/safety.md"

private data class SecurityOption(
    val text: String,
    val isCorrect: Boolean
)

private data class SecurityQuestion(
    val topic: String,
    val question: String,
    val options: List<SecurityOption>
)

/**
 * The quiz, built on every read so the texts follow a language switch. Options are listed with the right one first
 * (A); the screen always shows them shuffled. Keep the three options of a question about the same length in English,
 * so the longest or most careful-sounding one is not a giveaway.
 */
private val securityQuestions: List<SecurityQuestion>
    get() {
        val t = L.onboarding.securityReview
        return listOf(
            SecurityQuestion(
                topic = t.q1Topic,
                question = t.q1Question,
                options = listOf(
                    SecurityOption(t.q1OptionA, isCorrect = true),
                    SecurityOption(t.q1OptionB, isCorrect = false),
                    SecurityOption(t.q1OptionC, isCorrect = false)
                )
            ),
            SecurityQuestion(
                topic = t.q2Topic,
                question = t.q2Question,
                options = listOf(
                    SecurityOption(t.q2OptionA, isCorrect = true),
                    SecurityOption(t.q2OptionB, isCorrect = false),
                    SecurityOption(t.q2OptionC, isCorrect = false)
                )
            ),
            SecurityQuestion(
                topic = t.q3Topic,
                question = t.q3Question,
                options = listOf(
                    SecurityOption(t.q3OptionA, isCorrect = true),
                    SecurityOption(t.q3OptionB, isCorrect = false),
                    SecurityOption(t.q3OptionC, isCorrect = false)
                )
            ),
            SecurityQuestion(
                topic = t.q4Topic,
                question = t.q4Question,
                options = listOf(
                    SecurityOption(t.q4OptionA, isCorrect = true),
                    SecurityOption(t.q4OptionB, isCorrect = false),
                    SecurityOption(t.q4OptionC, isCorrect = false)
                )
            ),
            SecurityQuestion(
                topic = t.q5Topic,
                question = t.q5Question,
                options = listOf(
                    SecurityOption(t.q5OptionA, isCorrect = true),
                    SecurityOption(t.q5OptionB, isCorrect = false),
                    SecurityOption(t.q5OptionC, isCorrect = false)
                )
            ),
            SecurityQuestion(
                topic = t.q6Topic,
                question = t.q6Question,
                options = listOf(
                    SecurityOption(t.q6OptionA, isCorrect = true),
                    SecurityOption(t.q6OptionB, isCorrect = false),
                    SecurityOption(t.q6OptionC, isCorrect = false)
                )
            ),
            SecurityQuestion(
                topic = t.q7Topic,
                question = t.q7Question,
                options = listOf(
                    SecurityOption(t.q7OptionA, isCorrect = true),
                    SecurityOption(t.q7OptionB, isCorrect = false),
                    SecurityOption(t.q7OptionC, isCorrect = false)
                )
            )
        )
    }

/** A fresh random order of the options of every question (indexes into [SecurityQuestion.options]). */
private fun shuffledOptionOrder(questions: List<SecurityQuestion>): List<List<Int>> =
    questions.map { it.options.indices.shuffled() }

private sealed interface SecurityReviewStage {
    data object Intro : SecurityReviewStage
    data class Quiz(val attempt: Int, val index: Int) : SecurityReviewStage
    data class Result(val wrongCount: Int, val total: Int) : SecurityReviewStage
}

/**
 * Full-screen, non-dismissible security review shown once after setup/update/startup dialogs finish.
 * Only calls [onComplete] when the user passes every question or explicitly confirms skipping security.
 * If the app is closed before that, it stays uncompleted and starts again from the intro next launch.
 */
@Composable
fun SecurityReviewDialog(
    onComplete: () -> Unit
) {
    val context = LocalContext.current
    val questions = securityQuestions
    var stage by remember { mutableStateOf<SecurityReviewStage>(SecurityReviewStage.Intro) }
    var attempt by remember { mutableIntStateOf(0) }
    // a new order for every attempt (set in startQuiz); kept as indexes so the texts can follow a language switch
    var optionOrder by remember { mutableStateOf(shuffledOptionOrder(questions)) }
    var selectedOptionIdx by remember { mutableStateOf<Int?>(null) }
    var wrongCount by remember { mutableIntStateOf(0) }
    var showNeglectConfirm by remember { mutableStateOf(false) }

    val openSafetyGuide: () -> Unit = {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(SAFETY_GUIDE_URL)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    val startQuiz: () -> Unit = {
        attempt += 1
        optionOrder = shuffledOptionOrder(questions)
        selectedOptionIdx = null
        wrongCount = 0
        stage = SecurityReviewStage.Quiz(attempt = attempt, index = 0)
    }

    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        // Extra guard so system Back cannot dismiss or hide this review
        BackHandler(enabled = true) {}

        val accent = when (val s = stage) {
            is SecurityReviewStage.Result -> if (s.wrongCount == 0) QuotaGreen else QuotaRed
            else -> ClaudeTerracotta
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                accent.copy(alpha = 0.11f),
                                Color.Transparent,
                                Color.Transparent
                            )
                        )
                    )
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                AnimatedContent(
                    targetState = stage,
                    transitionSpec = {
                        (slideInHorizontally(
                            animationSpec = tween(320, easing = FastOutSlowInEasing),
                            initialOffsetX = { it / 3 }
                        ) + fadeIn(tween(260))) togetherWith
                            (slideOutHorizontally(
                                animationSpec = tween(260, easing = FastOutSlowInEasing),
                                targetOffsetX = { -it / 3 }
                            ) + fadeOut(tween(200)))
                    },
                    label = "security_review_stage"
                ) { currentStage ->
                    when (currentStage) {
                        SecurityReviewStage.Intro -> {
                            SecurityIntroContent(
                                accent = ClaudeTerracotta,
                                questionCount = questions.size,
                                onStartQuiz = startQuiz,
                                onSkipRequested = { showNeglectConfirm = true }
                            )
                        }

                        is SecurityReviewStage.Quiz -> {
                            val idx = currentStage.index
                            val q = questions[idx]
                            val options = optionOrder[idx].map { q.options[it] }
                            SecurityQuestionContent(
                                index = idx,
                                total = questions.size,
                                accent = ClaudeTerracotta,
                                question = q,
                                options = options,
                                selectedOptionIdx = selectedOptionIdx,
                                onSelectOption = { selectedOptionIdx = it },
                                onNext = {
                                    val chosen = selectedOptionIdx ?: return@SecurityQuestionContent
                                    val isRight = options[chosen].isCorrect
                                    val nextWrong = if (isRight) wrongCount else wrongCount + 1
                                    wrongCount = nextWrong
                                    selectedOptionIdx = null
                                    if (idx + 1 < questions.size) {
                                        stage = SecurityReviewStage.Quiz(attempt = currentStage.attempt, index = idx + 1)
                                    } else {
                                        stage = SecurityReviewStage.Result(
                                            wrongCount = nextWrong,
                                            total = questions.size
                                        )
                                    }
                                }
                            )
                        }

                        is SecurityReviewStage.Result -> {
                            SecurityResultContent(
                                wrongCount = currentStage.wrongCount,
                                total = currentStage.total,
                                onContinuePassed = onComplete,
                                onLearnMore = openSafetyGuide,
                                onRetake = startQuiz,
                                onIgnoreRequested = { showNeglectConfirm = true }
                            )
                        }
                    }
                }
            }
        }

        if (showNeglectConfirm) {
            AlertDialog(
                onDismissRequest = { showNeglectConfirm = false },
                icon = {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = QuotaRed,
                        modifier = Modifier.size(28.dp)
                    )
                },
                title = {
                    Text(
                        text = L.onboarding.securityReview.skipConfirmTitle,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                },
                text = {
                    Text(
                        text = L.onboarding.securityReview.skipConfirmText,
                        fontSize = 14.sp,
                        lineHeight = 20.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = { showNeglectConfirm = false },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ClaudeTerracotta,
                            contentColor = Color.White
                        )
                    ) {
                        Text(L.onboarding.securityReview.goBack)
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            showNeglectConfirm = false
                            onComplete()
                        }
                    ) {
                        Text(
                            text = L.onboarding.securityReview.proceedAnyway,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                        )
                    }
                }
            )
        }
    }
}

@Composable
private fun SecurityIntroContent(
    accent: Color,
    questionCount: Int,
    onStartQuiz: () -> Unit,
    onSkipRequested: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Spacer(Modifier.height(24.dp))
            Box(
                modifier = Modifier
                    .size(84.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(accent.copy(alpha = 0.28f), accent.copy(alpha = 0.06f))
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.Shield,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(42.dp)
                )
            }
            Spacer(Modifier.height(20.dp))
            Text(
                text = L.onboarding.securityReview.title,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = L.onboarding.securityReview.introLead,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = 22.sp,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = L.onboarding.securityReview.introBody(questionCount),
                fontSize = 14.sp,
                lineHeight = 21.sp,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f)
            )
            Spacer(Modifier.height(22.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = L.onboarding.securityReview.coversTitle,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = L.onboarding.securityReview.coversList,
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f)
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Button(
                onClick = onStartQuiz,
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
            ) {
                Text(
                    text = L.onboarding.securityReview.startQuiz,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
            }
            Spacer(Modifier.height(6.dp))
            TextButton(
                onClick = onSkipRequested,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = L.onboarding.securityReview.skipReview,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                )
            }
        }
    }
}

@Composable
private fun SecurityQuestionContent(
    index: Int,
    total: Int,
    accent: Color,
    question: SecurityQuestion,
    options: List<SecurityOption>,
    selectedOptionIdx: Int?,
    onSelectOption: (Int) -> Unit,
    onNext: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Top counter & segmented progress bar
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = L.onboarding.securityReview.questionProgress(index + 1, total),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                )
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = accent.copy(alpha = 0.14f)
                ) {
                    Text(
                        text = question.topic,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = accent,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                for (i in 0 until total) {
                    val active = i <= index
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(5.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(
                                if (active) accent.copy(alpha = if (i == index) 1f else 0.7f)
                                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
                            )
                    )
                }
            }
        }

        // Question & options
        Column(
            modifier = Modifier
                .weight(1f)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp)
        ) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = question.question,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 27.sp,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(20.dp))

            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                options.forEachIndexed { optionIdx, option ->
                    val selected = selectedOptionIdx == optionIdx
                    val borderColor = if (selected) accent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
                    val containerColor = if (selected) {
                        accent.copy(alpha = 0.10f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(containerColor)
                            .border(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = borderColor,
                                shape = RoundedCornerShape(16.dp)
                            )
                            // the whole row is one radio item for TalkBack ("selected, radio button"), the radio only draws
                            .selectable(selected = selected, role = Role.RadioButton) { onSelectOption(optionIdx) }
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        RadioButton(
                            selected = selected,
                            onClick = null,
                            colors = RadioButtonDefaults.colors(
                                selectedColor = accent,
                                unselectedColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                            ),
                            modifier = Modifier.size(22.dp).padding(top = 2.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = option.text,
                            fontSize = 14.5.sp,
                            lineHeight = 21.sp,
                            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
        }

        // Bottom Next button (no Previous)
        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            val isLast = index == total - 1
            Button(
                onClick = onNext,
                enabled = selectedOptionIdx != null,
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.White),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
            ) {
                Text(
                    text = if (isLast) L.onboarding.securityReview.seeResults else L.onboarding.securityReview.nextQuestion,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun SecurityResultContent(
    wrongCount: Int,
    total: Int,
    onContinuePassed: () -> Unit,
    onLearnMore: () -> Unit,
    onRetake: () -> Unit,
    onIgnoreRequested: () -> Unit
) {
    val passed = wrongCount == 0
    val correctCount = total - wrongCount
    val accent = if (passed) QuotaGreen else QuotaRed

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Spacer(Modifier.height(24.dp))
            Box(
                modifier = Modifier
                    .size(88.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(accent.copy(alpha = 0.28f), accent.copy(alpha = 0.06f))
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (passed) Icons.Outlined.VerifiedUser else Icons.Outlined.GppBad,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(44.dp)
                )
            }
            Spacer(Modifier.height(20.dp))
            Text(
                text = if (passed) L.onboarding.securityReview.passedTitle else L.onboarding.securityReview.failedTitle,
                fontSize = 25.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(10.dp))

            // Score badge
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = accent.copy(alpha = 0.14f)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (passed) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        text = if (passed) {
                            L.onboarding.securityReview.scorePassed(correctCount, total)
                        } else {
                            L.onboarding.securityReview.scoreFailed(wrongCount, correctCount, total)
                        },
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = accent
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
            Text(
                text = if (passed) {
                    L.onboarding.securityReview.passedBody
                } else {
                    L.onboarding.securityReview.failedBody(wrongCount, total)
                },
                fontSize = 14.5.sp,
                lineHeight = 22.sp,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.74f)
            )
            Spacer(Modifier.height(24.dp))
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (passed) {
                Button(
                    onClick = onContinuePassed,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = QuotaGreen, contentColor = Color.White),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                ) {
                    Text(
                        text = L.onboarding.securityReview.continueToApp,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                }
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = onLearnMore,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = L.onboarding.securityReview.readGuide,
                        fontSize = 13.sp
                    )
                }
            } else {
                Button(
                    onClick = onLearnMore,
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeTerracotta, contentColor = Color.White),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.MenuBook,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = L.onboarding.securityReview.learnSecurity,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onRetake,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = L.onboarding.securityReview.retakeQuiz,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center
                    )
                }
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = onIgnoreRequested,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = L.onboarding.securityReview.ignoreWarning,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
                    )
                }
            }
        }
    }
}
