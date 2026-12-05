"""Royal2 v2 - 5매치 순수 로직 테스트 (이미지 없이 그리드만 테스트)
서버에서 실행: /opt/royal2/venv/bin/python /opt/royal2/test_five.py
"""
import sys
sys.path.insert(0, "/opt/royal2")
import numpy as np
from app import ZeroMistakeServerEngine

eng = ZeroMistakeServerEngine()

def find_moves(grid, movable):
    """app.py와 동일한 교환 탐색 로직을 그리드에 적용해 검증한다.
    SPECIAL(0)은 movable이 False여도 일반 젬과 교환할 수 있고, 라인은
    일반 젬이 스페셜 자리로 이동한 위치에서만 평가한다."""
    rows, cols = grid.shape
    sim = grid.copy()
    moves = []
    for r in range(rows):
        for c in range(cols):
            c1 = int(sim[r, c])
            if c1 < 0:
                continue
            special1 = (c1 == 0)
            if not special1 and not movable[r, c]:
                continue
            for dr, dc in ((0, 1), (1, 0)):
                nr, nc = r + dr, c + dc
                if nr >= rows or nc >= cols:
                    continue
                c2 = int(sim[nr, nc])
                if c2 < 0:
                    continue
                special2 = (c2 == 0)
                if not special2 and not movable[nr, nc]:
                    continue
                if c1 == c2 or (special1 and special2):
                    continue
                sim[r, c], sim[nr, nc] = c2, c1
                candidates = []
                if not special2:
                    line = eng._five_line(sim, r, c)
                    if line:
                        candidates.append(line)
                if not special1:
                    line = eng._five_line(sim, nr, nc)
                    if line:
                        candidates.append(line)
                if candidates:
                    moves.append(((r, c), (nr, nc), max(candidates, key=len)))
                sim[r, c], sim[nr, nc] = c1, c2
    return moves

def base_grid():
    # 8x8, 의도적으로 3매치가 없는 패턴 (체스보드식 색 배치)
    g = np.array([
        [1, 2, 3, 4, 5, 1, 2, 3],
        [2, 3, 4, 5, 1, 2, 3, 4],
        [3, 4, 5, 1, 2, 3, 4, 5],
        [4, 5, 1, 2, 3, 4, 5, 1],
        [5, 1, 2, 3, 4, 5, 1, 2],
        [1, 2, 3, 4, 5, 1, 2, 3],
        [2, 3, 4, 5, 1, 2, 3, 4],
        [3, 4, 5, 1, 2, 3, 4, 5],
    ], dtype=np.int32)
    return g

def test_horizontal_five():
    g = base_grid()
    # 0행: 1,1,2,1,1 로 만들고 (1,2)=1로 둔다. (0,2)와 (1,2)를 교환하면 0행이 1x5가 된다.
    g[0, 0] = 1; g[0, 1] = 1; g[0, 2] = 2; g[0, 3] = 1; g[0, 4] = 1
    g[1, 2] = 1
    # 교환 후 0행에 기존 3매치가 생기지 않도록 주변을 정리한다 (이미 패턴이 3연속이 아님을 확인)
    movable = np.ones(g.shape, dtype=bool)
    moves = find_moves(g, movable)
    assert moves, "가로 5매치를 찾지 못했습니다"
    expected = {(0, 0), (0, 1), (0, 2), (0, 3), (0, 4)}
    assert any(len(m[2]) >= 5 and expected.issubset(set(m[2])) for m in moves), f"예상 라인 없음: {moves}"
    print("PASS horizontal 5:", moves[0])
    return True

def test_vertical_five():
    g = base_grid()
    # 0열: 2,2,1,2,2 로 만들고 (2,1)=2로 둔다. (2,0)과 (2,1)을 교환하면 0열이 2x5가 된다.
    g[0, 0] = 2; g[1, 0] = 2; g[2, 0] = 1; g[3, 0] = 2; g[4, 0] = 2
    g[2, 1] = 2
    movable = np.ones(g.shape, dtype=bool)
    moves = find_moves(g, movable)
    assert moves, "세로 5매치를 찾지 못했습니다"
    expected = {(0, 0), (1, 0), (2, 0), (3, 0), (4, 0)}
    assert any(len(m[2]) >= 5 and expected.issubset(set(m[2])) for m in moves), f"예상 라인 없음: {moves}"
    print("PASS vertical 5:", moves[0])
    return True

def test_blocked_breaks_line():
    g = base_grid()
    g[0, 0] = 1; g[0, 1] = 1; g[0, 2] = -2; g[0, 3] = 1; g[0, 4] = 1
    g[1, 2] = 1
    movable = np.ones(g.shape, dtype=bool)
    movable[0, 2] = False
    moves = find_moves(g, movable)
    # -2가 라인을 끊으므로 0행 5매치는 나오면 안 된다
    expected = {(0, 0), (0, 1), (0, 2), (0, 3), (0, 4)}
    assert not any(len(m[2]) >= 5 and expected.issubset(set(m[2])) for m in moves), f"BLOCKED를 뚫고 5매치로 잘못 판정: {moves}"
    print("PASS blocked breaks line")
    return True

def test_hole_breaks_line():
    g = base_grid()
    g[0, 0] = 1; g[0, 1] = 1; g[0, 2] = -1; g[0, 3] = 1; g[0, 4] = 1
    movable = np.ones(g.shape, dtype=bool)
    moves = find_moves(g, movable)
    assert not any(len(m[2]) >= 5 and m[2][0][0] == 0 for m in moves), f"HOLE을 뚫고 5매치로 잘못 판정: {moves}"
    print("PASS hole breaks line")
    return True

def test_locked_tile_in_line():
    # 잠긴 젬은 교환 쌍이 될 수 없지만, 라인의 중간 셀은 될 수 있다.
    # 0행: 1,1,1(잠김),1,2 / (0,4)와 (1,4)=1을 교환하면 0행이 1x5가 된다.
    g = base_grid()
    g[0, 0] = 1; g[0, 1] = 1; g[0, 2] = 1; g[0, 3] = 1; g[0, 4] = 2
    g[1, 4] = 1
    movable = np.ones(g.shape, dtype=bool)
    movable[0, 2] = False  # 잠김
    moves = find_moves(g, movable)
    assert moves, "잠긴 젬을 포함한 5매치를 찾지 못했습니다"
    expected = {(0, 0), (0, 1), (0, 2), (0, 3), (0, 4)}
    assert any(len(m[2]) >= 5 and expected.issubset(set(m[2])) for m in moves), f"예상 라인 없음: {moves}"
    print("PASS locked tile in line:", moves[0])
    return True

def test_existing_match3_not_deleted():
    g = base_grid()
    g[0, 0] = 1; g[0, 1] = 1; g[0, 2] = 1
    before = g.copy()
    assert eng._has_existing_match3(g) is True
    assert np.array_equal(g, before), "기존 3매치 진단이 그리드를 바꾸면 안 됩니다"
    print("PASS existing match3 is diagnostic only, grid unchanged")
    return True

def test_irregular_7x9():
    # 7행 9열, 불규칙 보드: 일부 셀이 HOLE
    g = np.array([
        [1, 2, 3, 4, 5, 1, 2, 3, -1],
        [2, 3, 4, 5, 1, 2, 3, 4, 5],
        [3, 4, 5, 1, 2, 3, 4, 5, 1],
        [4, 5, 1, 2, 3, 4, 5, 1, 2],
        [5, 1, 2, 3, 4, 5, 1, 2, 3],
        [1, 2, 3, 4, 5, 1, 2, 3, 4],
        [-1, 3, 4, 5, 1, 2, 3, 4, 5],
    ], dtype=np.int32)
    g[1, 0] = 1; g[1, 1] = 1; g[1, 2] = 2; g[1, 3] = 1; g[1, 4] = 1
    g[2, 2] = 1
    movable = np.ones(g.shape, dtype=bool)
    movable[g == -1] = False
    moves = find_moves(g, movable)
    assert moves, "7x9 불규칙 보드에서 5매치를 찾지 못했습니다"
    print("PASS irregular 7x9:", moves[0])
    return True

def test_special_swap():
    # 스페셜 교환: 0열이 [2,2,0,2,2]이고 (2,1)=2이다.
    # SPECIAL (2,0)과 (2,1)을 교환하면 0열이 2x5가 된다.
    # 스페셜 셀의 movable은 False이지만(실제 그리드와 동일) 교환은 허용된다.
    g = base_grid()
    g[0, 0] = 2; g[1, 0] = 2; g[2, 0] = 0; g[3, 0] = 2; g[4, 0] = 2
    g[2, 1] = 2
    movable = np.ones(g.shape, dtype=bool)
    movable[2, 0] = False  # SPECIAL
    moves = find_moves(g, movable)
    assert moves, "스페셜 교환 5매치를 찾지 못했습니다"
    expected = {(0, 0), (1, 0), (2, 0), (3, 0), (4, 0)}
    assert any(len(m[2]) >= 5 and expected.issubset(set(m[2])) for m in moves), f"예상 라인 없음: {moves}"
    assert any(m[0] == (2, 0) and m[1] == (2, 1) for m in moves), f"스페셜 교환 쌍 없음: {moves}"
    print("PASS special swap:", moves[0])
    return True

if __name__ == "__main__":
    test_horizontal_five()
    test_vertical_five()
    test_blocked_breaks_line()
    test_hole_breaks_line()
    test_locked_tile_in_line()
    test_existing_match3_not_deleted()
    test_irregular_7x9()
    test_special_swap()
    print("ALL TESTS PASSED")
