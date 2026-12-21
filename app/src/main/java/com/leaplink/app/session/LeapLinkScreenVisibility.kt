package com.leaplink.app.session

/**
 * A tela do LeapLink está à vista (entre o `onStart` e o `onStop` da `MainActivity`).
 * Com outro app na frente não há superfície para o vídeo da projeção, e quem espera
 * imagem precisa saber disso para não confundir "sem tela" com "conexão quebrada".
 */
object LeapLinkScreenVisibility {
    @Volatile var visible: Boolean = false
        private set

    fun set(value: Boolean) {
        visible = value
    }
}
