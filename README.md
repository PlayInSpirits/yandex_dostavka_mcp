# GroceryAI Android (`v0.6.4`)

Нативный клиент GroceryAI в стиле ChatGPT с 100% локальным потоковым русским голосом (**Vosk**, офлайн-модель `vosk-model-small-ru-0.22`), постоянным диалогом (автоочистка через **300 с** после полного подтверждения переноса в foreground), выбором AI-провайдера (`Google Gemini API` / `Локальная LLM (ПК)`) и переносом корзины в Яндекс Еду через `CartTransferEngine`.

## Сборка и тесты
- **Окружение и JVM unit-тесты:** `source scripts/dev-env.sh && gradle testDebugUnitTest --offline --no-daemon`
- **Эмулятор:** `./scripts/run-emu.sh`
- **Сборка подписанного релизного APK:** `dist/yandex-eda-mcp-v0.6.4.apk` (Wave 4; установка и проверка на Realme 12 5G ожидаются)

## Подключение к standalone-шлюзу
1. На ПК запустите шлюз и получите параметры сопряжения:
   ```sh
   uv --directory /home/chatgpt/ChatGPT/Яндекс_доставка_MCP run --offline --locked python scripts/gateway_ctl.py start
   uv --directory /home/chatgpt/ChatGPT/Яндекс_доставка_MCP run --offline --locked python scripts/gateway_ctl.py pairing
   ```
2. В приложении откройте **⚙ Настройки**:
   - Эмулятор: `https://10.0.2.2:8765`
   - Realme 12 5G по Wi-Fi: `https://<LAN-IP>:8765`
   - Введите SHA-256 пин TLS-сертификата и Bearer-токен (строгий HTTPS/TLS 1.2+ пиннинг на всех запросах; открытый HTTP по LAN не допускается).
   - Выберите AI-провайдер: **Google Gemini API** (по умолчанию) или **Локальная LLM (ПК)** (заглушка, переключение не сбрасывает диалог).
3. Аудио и промежуточный текст диктовки не покидают смартфон; журнал последней операции переноса ограничен без секретов.
