<div align="center">
  <img src="docs/volna-logo.svg" width="116" height="116" alt="Volna logo" />
  <h1>Volna</h1>
  <p><b>Автономный Android-плеер с гибридным аудиодвижком, умной волной, динамическими цветами и офлайн-кэшем</b></p>

  <p>
    <a href="https://github.com/Stocky-Vibecoding/Volna/releases/latest">
      <img src="https://img.shields.io/github/v/release/Stocky-Vibecoding/Volna?style=for-the-badge&color=4FA8FF&label=Release" alt="Latest Release" />
    </a>
    <img src="https://img.shields.io/badge/Android-7.0%2B-2EE6D6?style=for-the-badge&logo=android&logoColor=071022" alt="Android 7.0+" />
    <a href="LICENSE">
      <img src="https://img.shields.io/badge/License-GPL--3.0-B36BFF?style=for-the-badge" alt="GPL-3.0" />
    </a>
  </p>

  <p>
    <a href="https://github.com/Stocky-Vibecoding/Volna/releases/latest"><b>Скачать APK</b></a> ·
    <a href="#возможности">Возможности</a> ·
    <a href="#установка-и-перенос-данных">Установка</a> ·
    <a href="#благодарности-и-лицензия">Благодарности</a>
  </p>
</div>

---

## Возможности

* **Гибридный аудиодвижок:** Яндекс.Музыка (320 kbps) → ВКонтакте (с антицензурой) → YouTube Music (`InnerTubeX`) с метаданными и эталоном качества от Deezer.
* **«Моя волна» с живым маскотом:** переключаемый движок прямо в шторке волны — авторская **ИИ-волна (Gemini)** с балансом 50/50 РУ/зарубежка и 12-часовым антиповтором, либо нативные потоки **Яндекс.Музыки** (с родными фильтрами и обратной связью ротора), **ВКонтакте** и **YouTube Music** без цензуры и ИИ-треков.
* **Динамический интерфейс:** палитра всего приложения и неоновая обводка волны автоматически подстраиваются под цвета обложки текущего трека.
* **Кэш 4 ГБ и офлайн:** умное разделение кэша (3 ГБ под волну + 1 ГБ под защищённые лайки), опциональное сжатие AAC 192 kbps и прогрев 28 треков в дорогу в один тап.
* **Распознавание музыки:** определение треков как с микрофона, так и со **внутреннего звука устройства** (Android 10+, через `MediaProjection` — работает в наушниках поверх YouTube, Reels, Shorts и игр).
* **Звук и авто:** синхронизированные тексты песен, умная PCM-нормализация, эквалайзер, защита от «немого» audio offload на Android 15, Android Auto, Bluetooth-управление и виджеты.
* **Автономный профиль и бэкапы:** локальные лайки с сохранением порядка, локальный журнал прослушиваний, вход в **Telegram (TDLib)** с ручным и автоматическим бэкапом `.json.gz` в «Избранное», а также локальный экспорт/импорт конфигурации в `.json`.

---

## Установка и перенос данных

1. Перейди в раздел **[Releases](https://github.com/Stocky-Vibecoding/Volna/releases/latest)** и скачай `Volna.apk` (или `Volna-v1.0.0.apk`).
2. Установи на Android 7.0+ (`com.stocky.volna` ставится отдельно и не конфликтует с другими плеерами).
3. Если переезжаешь со старой сборки Metrolist++ — просто экспортируй `.json` бэкап там и загрузи его в настройках **Volna** (лайки, вкус, настройки и скробблы перенесутся автоматически).

---

## Сборка из исходников

```bash
./gradlew :androidApp:assembleCustomRelease
```

Для включения синхронизации через Telegram (TDLib) в CI задаются секреты репозитория `TG_API_ID` и `TG_API_HASH`.

---

## Благодарности и лицензия

Проект **Volna** создан на основе открытого кода **[Metrolist](https://github.com/MetrolistGroup/Metrolist)** (`MetrolistGroup/Metrolist`). Огромное спасибо авторам и контрибьюторам оригинального Metrolist за фундамент плеера, Compose-архитектуру, `InnerTubeX` и проработанный аудиодвижок Media3.

Распространяется под лицензией **[GNU General Public License v3.0 (GPL-3.0)](LICENSE)**.
