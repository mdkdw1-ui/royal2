# Royal2 v2 - 5매치 감지기 새로 고침

## 목적
로얄매치에서 한 번 움직여서 가로/세로 5개 일자가 되는 수를 알려줍니다.
격자 크기가 판마다 다르고, 각종 기믹이 있어도 동작하게 새로 만들었습니다.

## 파일
- `server/app.py` - 서버용, 934줄, FastAPI + OpenCV, 전체 파일
- `app/ZeroMistakeEngine.kt` - 앱용, 975줄, Kotlin + OpenCV, 전체 파일
- `server/requirements.txt` - 서버 의존성, 기존과 동일
- `server/test_five.py` - 5매치 순수 로직 테스트, 7개 케이스

## 서버 배포 상태
- 2026-12-05 배포 완료
- 서버: `amd-micro-2`, `155.248.176.76`, `/opt/royal2`
- 기존 파일은 `/opt/royal2/app.py.bak5`로 백업했습니다
- 서비스: `royal2.service`, 포트 `40001`, 실행 중
- 확인: `curl http://127.0.0.1:40001/health`
- 결과: `{"ok":true,"version":"2.0","templates":[1,2,3,4],"pitch_ratio":0.09351852}`
- 테스트: `/opt/royal2/venv/bin/python /opt/royal2/test_five.py` - 7개 전부 통과

## 앱 설치 방법
1. `app/ZeroMistakeEngine.kt`를 저장소의 아래 경로에 덮어씁니다.
   `app/src/main/java/com/example/helper/core/ZeroMistakeEngine.kt`
2. 다른 파일은 바꾸지 않습니다. `SolverService.kt`, `RemoteSolverClient.kt`, `GemTemplateStore.kt`는 그대로 둡니다.
3. 기존 방식대로 빌드합니다. GitHub Actions 빌드 또는 Android Studio 빌드를 씁니다.
4. 버전은 `version.txt`와 `app/build.gradle.kts`에서 1.079에서 1.080으로 올리는 것을 권장합니다.

## 바뀐 점 (v1 대비)
- 템플릿 전체 비교를 버렸습니다. 템플릿은 젬 중심 찾기용으로만 쓰고, 색은 셀 중심 HSV로 판정합니다.
- 그리드가 정해지면 빈 셀마다 중심을 다시 샘플링합니다. 템플릿이 놓친 젬을 복구하고, 기믹 셀을 올바르게 구분합니다.
- 기존 3매치를 지우지 않습니다. 진단용으로만 계산하고, 그리드를 바꾸지 않습니다.
- 같은 수를 2프레임 연속으로 봐야만 표시하던 방식을 없앴습니다. 수는 바로 표시하고, 그리드 해시가 같으면 stable=True를 표시합니다.
- 행/열을 3~12로 클램프하고, pitch를 이웃 거리 중앙값으로 매 프레임 다시 구합니다. 판마다 격자 크기가 달라도 됩니다.

## 셀 코드
| 코드 | 의미 | 5매치 |
| --- | --- | --- |
| 1~5 | 일반 젬 (빨강, 노랑, 초록, 파랑, 보라) | 색으로 셈, movable이면 교환 가능 |
| 0 | SPECIAL (로켓, 폭탄, TNT, 라이트볼, 프로펠러) | 색 없음, 라인 끊김, 교환 불가 |
| -2 | BLOCKED (상자, 돌, 꽃병, 둥지 등 장애물) | 색 없음, 라인 끊김, 교환 불가 |
| -1 | HOLE (플레이 불가 빈칸, 배경) | 색 없음, 라인 끊김, 교환 불가 |

잠긴 젬(체인, 얼음)은 색은 유지하고 movable=False입니다. 교환 쌍에는 쓸 수 없지만, 라인의 중간 셀은 될 수 있습니다.

## HSV 판정 기준 (서버와 앱 동일)
- 중심 40% 패치 평균 HSV, OpenCV H 0~179, S 0~255, V 0~255
- S<70 또는 V<50이면 일반 젬이 아님
- 빨강 H<10 또는 H>=170, 노랑 15~35, 초록 35~85, 파랑 85~135, 보라 135~170
- 템플릿 색과 HSV 색이 다르고, HSV 채도>120, 템플릿 마진<0.15이면 HSV를 믿습니다
- 바깥 링 흰색/갈색 비율>0.35이면 movable=False
- Hue 표준편차>30이면 SPECIAL

## API (서버)
- 기존 필드는 그대로입니다: moving, rows, cols, cellW, cellH, gems, moves
- 새로 추가: grid(2차원 int 배열), stable(bool), reason(str), existing_match3(bool)
- reason 값: ok, moving, no_board, no_gems, no_five, need_gems, decode_failed
- /health에 version "2.0"이 추가됐습니다
- /upload_gem, /clear_gems, /analyze, /debug/image, / 대시보드는 그대로입니다

## 사용 방법
1. 젬 등록은 기존과 같습니다. 빨강, 노랑, 초록, 파랑 순으로 보드의 일반 젬 중앙을 터치합니다. 보라는 선택 사항입니다.
2. 서버 모드(OCI)를 쓰면 앱에서 서버 주소를 `http://155.248.176.76:40001`로 설정합니다.
3. 게임을 플레이하면 5매치가 있을 때 화살표와 5 표시가 바로 뜹니다.
4. 디버그 화면은 `http://155.248.176.76:40001/`에서 확인합니다. 제목에 행x열, 젬 수, 수 개수, stable, reason이 표시됩니다.

## 테스트 (서버)
```bash
/opt/royal2/venv/bin/python /opt/royal2/test_five.py
```
- 가로 5, 세로 5, BLOCKED가 라인 끊기, HOLE이 라인 끊기, 잠긴 젬 포함 5, 기존 3매치는 그리드를 바꾸지 않음, 7x9 불규칙 보드
- 2026-12-05 기준 7개 전부 통과했습니다

## 주의 사항
- 템플릿 등록은 여전히 필요합니다. 4종 이상이 필요합니다.
- 서버 템플릿은 `/opt/royal2/templates_db/`에 있습니다. 앱에서 젬을 다시 등록하면 서버에도 업로드됩니다.
- 기믹이 완전히 새로운 종류이면 HSV 판정이 틀릴 수 있습니다. 그 판에서 디버그 이미지(`/debug/image`)를 확인하고, 색이 틀린 셀을 알려주시면 임계값을 조정합니다.
