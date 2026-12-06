package com.jtn.frigateviewer.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.asPainter
import coil3.compose.rememberConstraintsSizeResolver
import coil3.network.HttpException
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.ResourceRefused
import java.net.HttpURLConnection.HTTP_FORBIDDEN
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

@Composable
internal fun HistoricalPicture(urls: List<String>, loader: ImageLoader, permits: Semaphore? = null) {
    val context = LocalContext.current
    val size = rememberConstraintsSizeResolver()
    val sessionLost = LocalSessionLost.current
    var attempt by remember(urls) { mutableIntStateOf(0) }
    var picture by remember(urls, loader, attempt) { mutableStateOf<coil3.Image?>(null) }
    var failure by remember(urls, loader, attempt) { mutableStateOf<PictureFailure?>(null) }
    LaunchedEffect(urls, loader, attempt) {
        for (url in urls) {
            val request = ImageRequest.Builder(context).data(url).size(size).build()
            val result = if (permits == null) loader.execute(request) else permits.withPermit { loader.execute(request) }
            ensureActive()
            when (result) {
                is SuccessResult -> {
                    picture = result.image
                    return@LaunchedEffect
                }
                is ErrorResult -> {
                    val reason = pictureFailure(result.throwable)
                    if (reason != PictureFailure.Missing) {
                        failure = reason
                        if (reason == PictureFailure.ExpiredSession) sessionLost()
                        return@LaunchedEffect
                    }
                }
            }
        }
        failure = PictureFailure.Missing
    }
    Box(Modifier.fillMaxSize().then(size), contentAlignment = Alignment.Center) {
        picture?.let {
            Image(it.asPainter(context), stringResource(R.string.moment_picture), Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
        when (failure) {
            PictureFailure.Missing -> Text(stringResource(R.string.moment_no_frame), color = Color.White)
            PictureFailure.Denied -> Text(stringResource(R.string.moment_no_access), color = Color.White)
            PictureFailure.Retry -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.camera_picture_failed), color = Color.White)
                TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.retry)) }
            }
            null -> if (picture == null) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            PictureFailure.ExpiredSession -> Unit
        }
    }
}

private enum class PictureFailure { Missing, Denied, ExpiredSession, Retry }

private fun pictureFailure(error: Throwable): PictureFailure {
    val causes = generateSequence(error) { it.cause }.take(8)
    val status = causes.filterIsInstance<HttpException>().firstOrNull()?.response?.code
    return when {
        status == HTTP_UNAUTHORIZED || causes.any { it is AuthException } -> PictureFailure.ExpiredSession
        status == HTTP_FORBIDDEN || causes.any { it is ResourceRefused } -> PictureFailure.Denied
        status == HTTP_NOT_FOUND -> PictureFailure.Missing
        else -> PictureFailure.Retry
    }
}
