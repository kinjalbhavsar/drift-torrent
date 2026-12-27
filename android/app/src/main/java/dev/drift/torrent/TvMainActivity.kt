package dev.drift.torrent

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.drift.torrent.ui.tv.DriftTvApp
import dev.drift.torrent.ui.viewmodel.DriftViewModel

/**
 * Dedicated Android TV Leanback activity hosting the 10-foot Compose for TV interface.
 */
class TvMainActivity : ComponentActivity() {
    private lateinit var viewModel: DriftViewModel

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as DriftApplication
        viewModel = app.createViewModel()
        setContent {
            DriftTvApp(viewModel = viewModel)
        }
    }

    override fun onStart() {
        super.onStart()
        (application as DriftApplication).engineRepo.setForeground(true)
    }

    override fun onStop() {
        (application as DriftApplication).engineRepo.setForeground(false)
        super.onStop()
    }
}
