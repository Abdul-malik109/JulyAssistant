package com.july.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.july.assistant.ui.theme.JulyAssistantTheme

class MainActivity : ComponentActivity() {

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasMic()) startAssistant()
        else Toast.makeText(this, "Microphone permission required!", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            JulyAssistantTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    MainScreen(
                        modifier = Modifier.padding(innerPadding),
                        onStart = { ensurePermissionsAndStart() },
                        onStop = { stopService(Intent(this, AssistantService::class.java)) }
                    )
                }
            }
        }
        ensurePermissionsAndStart()
    }

    private fun hasMic() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissionsAndStart() {
        val need = mutableListOf<String>()
        if (!hasMic()) need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) need += Manifest.permission.POST_NOTIFICATIONS

        if (need.isEmpty()) startAssistant() else permLauncher.launch(need.toTypedArray())
    }

    private fun startAssistant() {
        ContextCompat.startForegroundService(this, Intent(this, AssistantService::class.java))
    }
}

@Composable
fun MainScreen(modifier: Modifier = Modifier, onStart: () -> Unit, onStop: () -> Unit) {
    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text = "July Assistant")
        Text(text = "Say: 'Hey July, open WhatsApp'", modifier = Modifier.padding(top = 8.dp))
        Button(onClick = onStart, modifier = Modifier.padding(top = 16.dp)) { Text("Start") }
        Button(onClick = onStop, modifier = Modifier.padding(top = 8.dp)) { Text("Stop") }
    }
}