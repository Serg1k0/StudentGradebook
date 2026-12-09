# Учёт успеваемости студентов

Журнал посещаемости и защиты практических работ на Java 17 и JavaFX. Данные хранятся в SQLite (`gradebook.db`).

## Запуск

На Windows запустите `run.bat`. Он собирает проект и открывает приложение. Готовый JAR также запускается командой `java -jar .\build\app\StudentGradebook.jar`.

В IntelliJ IDEA выберите JDK 17 для проекта и Gradle, укажите в настройках Gradle дистрибутив **Wrapper** и запустите задачу `run`.

## Сборка

Для сборки в терминале установите `JAVA_HOME` на каталог JDK 17 и выполните `.\gradlew.bat build`. Gradle Wrapper использует версию 9.4.1.

JAR находится в `build/app`.
