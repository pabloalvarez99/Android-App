package com.now.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowScreen(vm: NowViewModel = hiltViewModel()) {
    val states by vm.states.collectAsState()
    var input  by remember { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Now") })
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            // Campo de texto para actualizar estado propio
            OutlinedTextField(
                value         = input,
                onValueChange = { if (it.length <= 140) input = it },
                label         = { Text("¿Qué estás haciendo ahora?") },
                placeholder   = { Text("Max 140 caracteres") },
                modifier      = Modifier.fillMaxWidth(),
                maxLines      = 3,
                trailingIcon  = {
                    TextButton(
                        onClick  = {
                            vm.updateStatus(input)
                            input = ""
                        },
                        enabled  = input.isNotBlank(),
                    ) {
                        Text("OK")
                    }
                },
                supportingText = {
                    Text("${input.length}/140")
                }
            )

            Spacer(Modifier.height(16.dp))

            // Lista de estados de todos los usuarios en tiempo real
            LazyColumn {
                items(
                    items = states,
                    key   = { it.userId },  // Key estable para animaciones
                ) { status ->
                    ListItem(
                        headlineContent   = { Text(status.text) },
                        supportingContent = {
                            // Mostrar solo los últimos 8 caracteres del UUID para privacidad
                            Text("...${status.userId.takeLast(8)}")
                        },
                    )
                    HorizontalDivider()
                }

                if (states.isEmpty()) {
                    item {
                        Text(
                            text     = "Nadie está aquí aún. ¡Sé el primero!",
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }
        }
    }
}
