package app.submarine.ui

import org.junit.Assert.*
import org.junit.Test

class SettingsSearchTest {
    @Test fun findsEnglishTechnicalNamesInRussianSections() {
        assertTrue(settingsSearchMatches("webrtc","network","Соединение","Состояние сети"))
        assertTrue(settingsSearchMatches("YGGDRASIL","calls","Звонки","Звонки и видео"))
        assertTrue(settingsSearchMatches("PythonAnywhere","hosting-search","Сервер приглашений","Продление"))
        assertTrue(settingsSearchMatches("firebase","notifications","Уведомления","Фоновая работа"))
        assertTrue(settingsSearchMatches("gif","general","Основные","Чаты"))
        assertFalse(settingsSearchMatches("pythonanywhere","appearance","Оформление","Шрифты"))
    }

    @Test fun findsTransliteratedRussianLabels() {
        assertTrue(settingsSearchMatches("uvedomleniya","notifications","Уведомления","Сообщения"))
        assertTrue(settingsSearchMatches("khranilishche","attachment-storage-search","Хранилище","Кэш"))
    }
}
