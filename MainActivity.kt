package cam

import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text

class MainActivity : ComponentActivity() {
  override fun onCreate(s: Bundle?) {
    super.onCreate(s)
    Thread.setDefaultUncaughtExceptionHandler { _, e ->
      runOnUiThread {
        setContentView(ScrollView(this).apply {
          addView(TextView(this@MainActivity).apply {
            text = e.stackTraceToString().take(2500)
            setPadding(32, 64, 32, 64)
          })
        })
      }
    }
    try {
      setContent { MaterialTheme { Text("BudgetCam Crash Probe") } }
    } catch (e: Throwable) {
      setContentView(TextView(this).apply {
        text = e.stackTraceToString().take(2500)
        setPadding(32, 64, 32, 64)
      })
    }
  }
}
