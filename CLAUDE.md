# 작업 규칙

## 작업이 끝나면: main에 올리고 릴리즈 배포

기능 추가·수정 작업을 마치면 따로 묻지 않고 아래 순서로 배포까지 진행합니다.

1. 릴리즈 노트 `docs/releases/v<다음 버전>.md`를 한국어로 쓰고 README 기능 목록에 한 줄을 추가합니다.
   다음 버전은 가장 최근 태그(`v0.1.x`)의 패치 번호 + 1입니다.
2. 작업 브랜치에 커밋·푸시한 뒤 `main`에 fast-forward로 올립니다 (`git push origin HEAD:main`).
3. Release 워크플로를 `main`에서 실행합니다. 태그 `v<버전>`과 GitHub Release가 만들어집니다.
   `gh api -X POST repos/lemon7679/note-android/actions/workflows/release.yml/dispatches -f ref=main -f 'inputs[version]=<버전>'`
4. 실행 결과(성공·실패)를 확인해 알려 줍니다.

- 같은 기능은 Android(note-android)와 iPad(note-ipad) 양쪽에 함께 넣고, 둘 다 배포합니다.
- 필기 엔진(note-core)을 바꿨다면 note-core의 `main`을 먼저 올린 뒤 앱을 릴리즈합니다 (앱 릴리즈는 note-core `main`으로 빌드됩니다).
- 이 환경에는 Android SDK가 없습니다. 컴파일 확인이 필요하면 dl.google.com에서 명령줄 도구를 받아 `:app:compileDebugKotlin`을 돌립니다.
