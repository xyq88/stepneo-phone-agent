"""生成 17x23 点阵图给 StepOS 背屏。'#' 亮，'.' 灭。
用法: python3 gen_dot.py > dot.txt
背屏 = 17x23 MiniLED，setBackScreenAgentFrame 收 391 个 0-255 亮度值。"""

W, H = 17, 23
g = [['.'] * W for _ in range(H)]


def px(x, y):
    if 0 <= x < W and 0 <= y < H:
        g[y][x] = '#'


# ₿ 定稿（用户手绘 v4）：内容 11 行（y=6..16，垂直居中）
# 上下各 1 行竖笔 x=6 / x=8（在字身 x=4..10 内居中）；
# B 身左竖 x=5,6、右竖 x=9,10，但每个半格的中间行右侧收掉 x=9（腰部内凹）；
# 顶/底横 x=4..9，中横 x=5..10
px(6, 6); px(8, 6)                          # 上方两根竖笔
for x in range(4, 10):                      # 顶横
    px(x, 7)


def body(y, waist=False):                   # 一行 B 身；waist=True 时右侧只留 x=10
    px(5, y); px(6, y)
    if waist:
        px(10, y)
    else:
        px(9, y); px(10, y)


body(8)
body(9, waist=True)
body(10)
for x in range(5, 11):                      # 中横
    px(x, 11)
body(12)
body(13, waist=True)
body(14)
for x in range(4, 10):                      # 底横
    px(x, 15)
px(6, 16); px(8, 16)                        # 下方两根竖笔

print('\n'.join(''.join(r) for r in g))
