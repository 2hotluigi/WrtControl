package dev.angel.wrtcontrol.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import dev.angel.wrtcontrol.parental.ApplyPhase
import dev.angel.wrtcontrol.raw
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** La tarjeta de "Aplicando…" flota solo cuando la lista ya no enseña su principio, y se va al acabar. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FloatingApplyingTest {

    @get:Rule
    val compose = createComposeRule()

    private var progress by mutableStateOf<ChangeProgress?>(ChangeProgress(raw("Pausando a Ana…"), ApplyPhase.Applying))
    private lateinit var list: LazyListState

    private fun screen() = compose.setContent {
        list = rememberLazyListState()
        Box(Modifier.fillMaxSize()) {
            LazyColumn(state = list) {
                progress?.let { item { ApplyingBanner(it) } }
                items(ROWS) { Text("Fila $it", Modifier.height(80.dp)) }
            }
            FloatingApplying(progress, list)
        }
    }

    @Test
    fun `arriba del todo no flota, ya se ve la de la lista`() {
        screen()
        compose.onNodeWithTag("applying").assertExists()
        compose.onNodeWithTag("applying-floating").assertDoesNotExist()
    }

    @Test
    fun `con la lista desplazada flota, y se va al acabar el cambio`() {
        screen()
        compose.runOnIdle { runBlocking { list.scrollToItem(ROWS / 2) } }
        compose.onNodeWithTag("applying-floating").assertExists()

        progress = null
        compose.waitForIdle()
        compose.onNodeWithTag("applying-floating").assertDoesNotExist()
    }

    private companion object {
        const val ROWS = 40
    }
}
