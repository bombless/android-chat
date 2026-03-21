package com.openclaw.androidchat

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.openclaw.androidchat.ui.ChatScreen
import com.openclaw.androidchat.ui.theme.OpenClawChatTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OpenClawChatTheme {
                ChatScreen()
            }
        }
    }
}
