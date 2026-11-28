# Добавить workflow и запушить — только с телефона (Termux)

Репозиторий: `https://github.com/gladysevkola9999-svg/auto-klicker`
Ветка: `main`

---

## Шаг 0. Зайти в папку проекта

Папка может называться по-разному. Проверьте, где вы:

```bash
ls ~
```

Дальше используйте ту, в которой лежит `settings.gradle.kts`:

```bash
cd ~/auto-klicker        # или: cd ~/mc/mc-autoclicker
ls settings.gradle.kts
```

Если файл нашёлся — вы в правильной папке.

---

## Шаг 1. Проверить, есть ли уже workflow

```bash
ls -la .github/workflows/
```

- Если видите `build.yml` — **переходите к шагу 3**.
- Если пишет `No such file or directory` — делайте шаг 2.

---

## Шаг 2. Создать `.github/workflows/build.yml`

Скопируйте **весь блок целиком** и вставьте в Termux одной вставкой, затем Enter:

```bash
mkdir -p .github/workflows
cat > .github/workflows/build.yml <<'EOF'
name: Build APK

on:
  push:
    branches: [ "main", "master" ]
  workflow_dispatch:

jobs:
  build:
    name: Build debug APK
    runs-on: ubuntu-latest

    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Set up JDK 17
        uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: '17'

      - name: Setup Gradle
        uses: gradle/actions/setup-gradle@v4

      - name: Make gradlew executable
        run: chmod +x ./gradlew

      - name: Build debug APK
        run: ./gradlew assembleDebug --no-daemon --stacktrace

      - name: Upload APK
        uses: actions/upload-artifact@v4
        with:
          name: mc-autoclicker-debug-apk
          path: app/build/outputs/apk/debug/*.apk
          if-no-files-found: error
          retention-days: 30
EOF
```

Проверить, что файл создался:

```bash
cat .github/workflows/build.yml
```

---

## Шаг 3. Убедиться, что `.github` не игнорируется

```bash
grep -n "github" .gitignore
```

Если что-то нашлось (например строка `.github`) — удалите эту строку:

```bash
sed -i '/\.github/d' .gitignore
```

Если ничего не нашлось — всё хорошо, идём дальше.

---

## Шаг 4. Коммит и push

```bash
git add .github/workflows/build.yml
git commit -m "Add GitHub Actions workflow for APK build"
git push origin main
```

Если git спросит логин/пароль:

- `Username:` → `gladysevkola9999-svg`
- `Password:` → **токен** `ghp_...` (не пароль от GitHub!)

Токен должен иметь галочки **`repo`** и **`workflow`**.
Создать/пересоздать: https://github.com/settings/tokens → Generate new token (classic).

Если пишет `Invalid username or token` — Termux запомнил старый пароль:

```bash
git config --global --unset credential.helper
git push origin main
```

---

## Шаг 5. Запустить сборку

1. Откройте в браузере: `https://github.com/gladysevkola9999-svg/auto-klicker/actions`
2. Должен появиться запуск **Build APK** с жёлтой точкой (сборка идёт 3–7 минут).
3. Если запуска нет — нажмите **Build APK** в левом списке → кнопка **Run workflow** → **Run workflow**.
4. Дождитесь зелёной галочки.

---

## Шаг 6. Скачать APK

1. Откройте завершённый запуск (зелёная галочка).
2. Прокрутите вниз до блока **Artifacts**.
3. Нажмите **mc-autoclicker-debug-apk** — скачается `.zip`.
4. Распакуйте (в файловом менеджере телефона) — внутри `app-debug.apk`.
5. Откройте APK → разрешите установку из этого источника → **Установить**.

---

## Если сборка упала (красный крест)

1. Откройте запуск → нажмите на шаг с красным крестом.
2. Скопируйте последние 20–30 строк лога.
3. Пришлите их в чат — разберём.

Частые причины:

| Ошибка в логе | Что делать |
|---|---|
| `gradlew: Permission denied` | `git update-index --chmod=+x gradlew && git commit -m fix && git push` |
| `gradlew: not found` | В репозитории нет wrapper — залейте `gradlew`, `gradlew.bat`, `gradle/wrapper/*` |
| `Could not resolve com.android.tools.build:gradle` | Проверьте, что `settings.gradle.kts` содержит `google()` |
| `SDK location not found` | В workflow не хватает `android-actions/setup-android@v3` — пришлите лог |
