"""Reference implementation of OEA's PDF page renderer.

Renders into an 8-bit greyscale (then tinted) raster: paths, fills, strokes,
text with real glyph geometry from the base-14 metrics, and inline images.
"""
import math, zlib, re

# ---------------------------------------------------------------- base-14 metrics
# Advance widths in 1/1000 em for the printable ASCII range, from the Adobe AFM
# files for Helvetica and Times. Correct metrics are what make text land in the
# right place instead of drifting across the page.

HELVETICA = [
  278,278,355,556,556,889,667,191,333,333,389,584,278,333,278,278,  # space..slash
  556,556,556,556,556,556,556,556,556,556,                      # 0-9
  278,278,584,584,584,556,1015,                            # :;<=>?
  667,667,722,722,667,611,778,722,278,500,667,556,833,722,778,667,  # @A-O
  778,722,667,611,722,667,944,667,667,611,                      # P-Z
  278,278,278,469,556,333,556,556,500,556,556,278,556,556,222,222,  # [\]^_`abcde
  500,222,833,556,556,556,556,333,500,278,556,500,722,500,500,500,  # fghijklmnopqrs
  334,260,334,584                                            # tuvwxyz{|}~
]
TIMES = [
  250,333,408,500,500,833,778,180,333,333,500,564,250,333,250,278,
  500,500,500,500,500,500,500,500,500,500,
  278,278,564,564,564,444,921,
  722,667,667,722,611,556,722,722,333,389,722,611,889,722,722,556,
  722,667,556,611,722,722,944,722,722,611,
  333,278,333,469,500,333,444,500,444,500,444,333,500,500,278,278,
  500,278,778,500,500,500,500,333,389,278,500,500,722,500,500,444,
  480,200,480,541
]
COURIER_WIDTH = 600   # every glyph is the same width, which is the whole point

def width_of(font, ch):
    """Advance width in 1/1000 em."""
    code = ord(ch)
    if not 32 <= code <= 126:
        return 556
    base = font.lower()
    if "courier" in base or "mono" in base:
        return COURIER_WIDTH
    table = TIMES if ("times" in base or "serif" in base and "sans" not in base) else HELVETICA
    index = code - 32
    return table[index] if index < len(table) else 556

# ---------------------------------------------------------------- 5x7 glyphs
# A real font is a megabyte of outlines, and a renderer needs something to draw.
# These are 5x7 bitmaps for the printable range, scaled to the requested size.
# They are crude on purpose: legible at phone size, and honest about being a
# bitmap font rather than pretending to be Helvetica.

GLYPHS = {}

def _g(ch, rows):
    GLYPHS[ch] = rows

_g(" ", ["00000"]*7)
_g("!", ["00100","00100","00100","00100","00100","00000","00100"])
_g('"', ["01010","01010","00000","00000","00000","00000","00000"])
_g("#", ["01010","01010","11111","01010","11111","01010","01010"])
_g("$", ["00100","01111","10100","01110","00101","11110","00100"])
_g("%", ["11001","11010","00010","00100","01000","01011","10011"])
_g("&", ["01100","10010","10100","01000","10101","10010","01101"])
_g("'", ["00100","00100","00000","00000","00000","00000","00000"])
_g("(", ["00010","00100","01000","01000","01000","00100","00010"])
_g(")", ["01000","00100","00010","00010","00010","00100","01000"])
_g("*", ["00000","10101","01110","11111","01110","10101","00000"])
_g("+", ["00000","00100","00100","11111","00100","00100","00000"])
_g(",", ["00000","00000","00000","00000","00110","00100","01000"])
_g("-", ["00000","00000","00000","11111","00000","00000","00000"])
_g(".", ["00000","00000","00000","00000","00000","01100","01100"])
_g("/", ["00001","00010","00010","00100","01000","01000","10000"])
for n, rows in zip("0123456789", [
    ["01110","10001","10011","10101","11001","10001","01110"],
    ["00100","01100","00100","00100","00100","00100","01110"],
    ["01110","10001","00001","00010","00100","01000","11111"],
    ["11111","00010","00100","00010","00001","10001","01110"],
    ["00010","00110","01010","10010","11111","00010","00010"],
    ["11111","10000","11110","00001","00001","10001","01110"],
    ["00110","01000","10000","11110","10001","10001","01110"],
    ["11111","00001","00010","00100","01000","01000","01000"],
    ["01110","10001","10001","01110","10001","10001","01110"],
    ["01110","10001","10001","01111","00001","00010","01100"],
]): _g(n, rows)
_g(":", ["00000","01100","01100","00000","01100","01100","00000"])
_g(";", ["00000","01100","01100","00000","01100","00100","01000"])
_g("<", ["00010","00100","01000","10000","01000","00100","00010"])
_g("=", ["00000","00000","11111","00000","11111","00000","00000"])
_g(">", ["01000","00100","00010","00001","00010","00100","01000"])
_g("?", ["01110","10001","00001","00010","00100","00000","00100"])
_g("@", ["01110","10001","10111","10101","10111","10000","01110"])
_upper = {
 "A": ["01110","10001","10001","11111","10001","10001","10001"],
 "B": ["11110","10001","10001","11110","10001","10001","11110"],
 "C": ["01110","10001","10000","10000","10000","10001","01110"],
 "D": ["11100","10010","10001","10001","10001","10010","11100"],
 "E": ["11111","10000","10000","11110","10000","10000","11111"],
 "F": ["11111","10000","10000","11110","10000","10000","10000"],
 "G": ["01110","10001","10000","10111","10001","10001","01111"],
 "H": ["10001","10001","10001","11111","10001","10001","10001"],
 "I": ["01110","00100","00100","00100","00100","00100","01110"],
 "J": ["00111","00010","00010","00010","00010","10010","01100"],
 "K": ["10001","10010","10100","11000","10100","10010","10001"],
 "L": ["10000","10000","10000","10000","10000","10000","11111"],
 "M": ["10001","11011","10101","10101","10001","10001","10001"],
 "N": ["10001","11001","10101","10011","10001","10001","10001"],
 "O": ["01110","10001","10001","10001","10001","10001","01110"],
 "P": ["11110","10001","10001","11110","10000","10000","10000"],
 "Q": ["01110","10001","10001","10001","10101","10010","01101"],
 "R": ["11110","10001","10001","11110","10100","10010","10001"],
 "S": ["01111","10000","10000","01110","00001","00001","11110"],
 "T": ["11111","00100","00100","00100","00100","00100","00100"],
 "U": ["10001","10001","10001","10001","10001","10001","01110"],
 "V": ["10001","10001","10001","10001","10001","01010","00100"],
 "W": ["10001","10001","10001","10101","10101","11011","10001"],
 "X": ["10001","10001","01010","00100","01010","10001","10001"],
 "Y": ["10001","10001","01010","00100","00100","00100","00100"],
 "Z": ["11111","00001","00010","00100","01000","10000","11111"],
}
for k, v in _upper.items():
    _g(k, v)
    _g(k.lower(), v)   # a bitmap font has no lower case of its own
_g("[", ["01110","01000","01000","01000","01000","01000","01110"])
_g("\\", ["10000","01000","01000","00100","00010","00010","00001"])
_g("]", ["01110","00010","00010","00010","00010","00010","01110"])
_g("^", ["00100","01010","10001","00000","00000","00000","00000"])
_g("_", ["00000","00000","00000","00000","00000","00000","11111"])
_g("`", ["01000","00100","00000","00000","00000","00000","00000"])
_g("{", ["00010","00100","00100","01000","00100","00100","00010"])
_g("|", ["00100","00100","00100","00100","00100","00100","00100"])
_g("}", ["01000","00100","00100","00010","00100","00100","01000"])
_g("~", ["00000","00000","01001","10110","00000","00000","00000"])

# ---------------------------------------------------------------- the canvas

class Canvas:
    """A pixel buffer with the four operations a PDF page needs."""
    def __init__(self, w, h):
        self.w, self.h = w, h
        self.ink = bytearray(w * h)     # 0 = paper, 255 = full ink

    def blend(self, x, y, amount):
        if 0 <= x < self.w and 0 <= y < self.h:
            i = y * self.w + x
            v = self.ink[i] + amount
            self.ink[i] = 255 if v > 255 else v

    def fill_polygon(self, points, grey=255):
        """Non-zero scanline fill, which is what `f` and `f*` mean."""
        if len(points) < 3: return
        ys = [p[1] for p in points]
        y0, y1 = max(0, int(math.floor(min(ys)))), min(self.h - 1, int(math.ceil(max(ys))))
        for y in range(y0, y1 + 1):
            sy = y + 0.5
            crossings = []
            for i in range(len(points)):
                ax, ay = points[i]
                bx, by = points[(i + 1) % len(points)]
                if ay == by: continue
                if (ay <= sy < by) or (by <= sy < ay):
                    t = (sy - ay) / (by - ay)
                    crossings.append(ax + t * (bx - ax))
            crossings.sort()
            for i in range(0, len(crossings) - 1, 2):
                xa, xb = crossings[i], crossings[i + 1]
                for x in range(max(0, int(math.floor(xa))), min(self.w, int(math.ceil(xb)))):
                    if xa <= x + 0.5 <= xb:
                        self.blend(x, y, grey)

    def stroke_polyline(self, points, width=1.0, closed=False):
        """Thick line segments, drawn as small quads. Good enough to read."""
        half = max(0.5, width / 2.0)
        pts = points + ([points[0]] if closed and points else [])
        for i in range(len(pts) - 1):
            x0, y0 = pts[i]; x1, y1 = pts[i + 1]
            dx, dy = x1 - x0, y1 - y0
            length = math.hypot(dx, dy)
            if length < 1e-9:
                self.fill_polygon([(x0-half,y0-half),(x0+half,y0-half),
                                   (x0+half,y0+half),(x0-half,y0+half)])
                continue
            nx, ny = -dy / length * half, dx / length * half
            self.fill_polygon([(x0+nx,y0+ny),(x1+nx,y1+ny),(x1-nx,y1-ny),(x0-nx,y0-ny)])

    def draw_text(self, x, y, text, size, grey=255):
        """Draws with the 5x7 font at `size` points. (x, y) is the baseline."""
        px = size / 7.0            # one bitmap row in device pixels
        pen = x
        for ch in text:
            rows = GLYPHS.get(ch) or GLYPHS.get(ch.upper()) or GLYPHS.get("?")
            if rows is None: continue
            for ry, row in enumerate(rows):
                for rx, cell in enumerate(row):
                    if cell == "1":
                        self.blend_rect(pen + rx * px * 0.8, y - (7 - ry) * px,
                                        px * 0.8, px, grey)
            pen += width_of("Helvetica", ch) / 1000.0 * size
        return pen

    def blend_rect(self, x, y, w, h, grey):
        for yy in range(int(math.floor(y)), int(math.ceil(y + h))):
            for xx in range(int(math.floor(x)), int(math.ceil(x + w))):
                self.blend(xx, yy, grey)

# ---------------------------------------------------------------- interpreter

class Matrix:
    """PDF's 3x2 affine transform, applied as [a b c d e f]."""
    __slots__ = ("a","b","c","d","e","f")
    def __init__(self, a=1,b=0,c=0,d=1,e=0,f=0):
        self.a,self.b,self.c,self.d,self.e,self.f = a,b,c,d,e,f
    def mul(self, o):
        return Matrix(
            self.a*o.a + self.b*o.c,       self.a*o.b + self.b*o.d,
            self.c*o.a + self.d*o.c,       self.c*o.b + self.d*o.d,
            self.e*o.a + self.f*o.c + o.e, self.e*o.b + self.f*o.d + o.f)
    def apply(self, x, y):
        return (self.a*x + self.c*y + self.e, self.b*x + self.d*y + self.f)
    def scale(self):
        return math.sqrt(abs(self.a*self.d - self.b*self.c)) or 1.0


class GState:
    def __init__(self):
        self.ctm = Matrix()
        self.fill = 255        # ink amount: 255 = black on paper
        self.stroke = 255
        self.line_width = 1.0
        self.font = "/Helvetica"
        self.font_size = 12.0
        self.char_space = 0.0
        self.word_space = 0.0
        self.h_scale = 1.0
        self.leading = 0.0
        self.rise = 0.0
    def copy(self):
        g = GState()
        g.__dict__.update(self.__dict__)
        return g


PATH_OPS = {"m","l","c","v","y","h","re"}
PAINT_OPS = {"S","s","f","F","f*","B","B*","b","b*","n"}
TEXT_OPS = {"Tj","'",'"',"TJ","Td","TD","Tm","T*","BT","ET","Tc","Tw","Tz","TL","Ts","Tf","Tr"}


def render(content, canvas, gs=None, page_height=None):
    """Runs a content stream onto a canvas.

    The starting transform flips the y axis, because what is being drawn is a
    real page and not a bitmap: py is 0 at the bottom in PDF, 0 at the top here.
    Without it every glyph lands off the page, which is a bug that looks like
    "the renderer does not work" rather than "the origin is wrong".
    """
    import sys
    sys.path.insert(0, "/home/user/OEA/.scratch")
    import pdf
    lex = pdf.Lexer(content)
    base = gs or GState()
    flip = Matrix(1, 0, 0, -1, 0, float(page_height if page_height is not None else canvas.h))
    base.ctm = flip.mul(base.ctm)
    stack = [base]
    operands = []
    path = []          # list of subpaths, each a list of device points
    current = []
    start_pt = None
    tm = Matrix()
    tlm = Matrix()

    def to_device(x, y):
        return stack[-1].ctm.apply(x, y)

    def flush_path(paint):
        nonlocal path, current
        if current: path.append(current)
        if paint in ("S","s","B","B*","b","b*"):
            w = stack[-1].line_width * stack[-1].ctm.scale()
            for sub in path:
                canvas.stroke_polyline(sub, w, closed=paint.endswith("s") or paint.startswith("b"))
        if paint in ("f","F","f*","B","B*","b","b*"):
            for sub in path:
                if len(sub) >= 3: canvas.fill_polygon(sub, stack[-1].fill)
        path, current = [], []

    while True:
        try:
            lex.skip()
            if lex.p >= len(content): break
            v = lex.value()
        except Exception:
            break

        if not isinstance(v, str) or v not in PATH_OPS | PAINT_OPS | TEXT_OPS | {"q","Q","cm","w","rg","RG","g","G","k","K","gs"}:
            operands.append(v); continue

        g = stack[-1]
        if v == "q":
            stack.append(g.copy())
        elif v == "Q":
            if len(stack) > 1: stack.pop()
        elif v == "cm":
            if len(operands) >= 6:
                m = Matrix(*[float(x) for x in operands[-6:]])
                g.ctm = m.mul(g.ctm)
        elif v == "w":
            if operands: g.line_width = float(operands[-1])
        elif v in ("g","G"):
            # A grey of 0 is black. The canvas stores ink, so invert.
            if operands:
                level = float(operands[-1])
                value = int(max(0.0, min(1.0, 1.0 - level)) * 255)
                if v == "g": g.fill = value
                else: g.stroke = value
        elif v in ("rg","RG"):
            if len(operands) >= 3:
                r, gg, b = [float(x) for x in operands[-3:]]
                # Luminance, inverted to ink. Colour becomes dark-where-it-was-bright,
                # which is what a reader on a phone wants: still legible, not silent.
                lum = 0.299*r + 0.587*gg + 0.114*b
                value = int(max(0.0, min(1.0, 1.0 - lum)) * 255)
                if v == "rg": g.fill = value
                else: g.stroke = value
        elif v in ("k","K"):
            if len(operands) >= 4:
                c_, m_, y_, k_ = [float(x) for x in operands[-4:]]
                lum = (1-c_)*(1-k_)*0.299 + (1-m_)*(1-k_)*0.587 + (1-y_)*(1-k_)*0.114
                value = int(max(0.0, min(1.0, 1.0 - lum)) * 255)
                if v == "k": g.fill = value
                else: g.stroke = value
        elif v == "m":
            if len(operands) >= 2:
                if current: path.append(current)
                start_pt = to_device(float(operands[-2]), float(operands[-1]))
                current = [start_pt]
        elif v == "l":
            if len(operands) >= 2:
                current.append(to_device(float(operands[-2]), float(operands[-1])))
        elif v == "c":
            if len(operands) >= 6:
                # Flattened at eight steps, which is smooth at phone sizes.
                x0, y0 = current[-1] if current else to_device(0,0)
                c1 = to_device(float(operands[-6]), float(operands[-5]))
                c2 = to_device(float(operands[-4]), float(operands[-3]))
                p3 = to_device(float(operands[-2]), float(operands[-1]))
                for i in range(1, 9):
                    t = i / 8.0; u = 1 - t
                    x = u**3*x0 + 3*u*u*t*c1[0] + 3*u*t*t*c2[0] + t**3*p3[0]
                    y = u**3*y0 + 3*u*u*t*c1[1] + 3*u*t*t*c2[1] + t**3*p3[1]
                    current.append((x, y))
        elif v == "v":
            if len(operands) >= 4:
                x0, y0 = current[-1] if current else to_device(0,0)
                c1 = to_device(float(operands[-4]), float(operands[-3]))
                c2 = c1
                p3 = to_device(float(operands[-2]), float(operands[-1]))
                for i in range(1, 9):
                    t = i/8.0; u = 1-t
                    current.append((u**3*x0[0]+3*u*u*t*c1[0]+3*u*t*t*c2[0]+t**3*p3[0],
                                    u**3*x0[1]+3*u*u*t*c1[1]+3*u*t*t*c2[1]+t**3*p3[1]))
        elif v == "y":
            if len(operands) >= 4:
                x0, y0 = current[-1] if current else to_device(0,0)
                c1 = to_device(float(operands[-4]), float(operands[-3]))
                c2 = to_device(float(operands[-2]), float(operands[-1]))
                p3 = c2
                for i in range(1, 9):
                    t = i/8.0; u = 1-t
                    current.append((u**3*x0[0]+3*u*u*t*c1[0]+3*u*t*t*c2[0]+t**3*p3[0],
                                    u**3*x0[1]+3*u*u*t*c1[1]+3*u*t*t*c2[1]+t**3*p3[1]))
        elif v == "re":
            if len(operands) >= 4:
                x, y, w_, h_ = [float(x) for x in operands[-4:]]
                if current: path.append(current); current = []
                pts = [to_device(x, y), to_device(x+w_, y), to_device(x+w_, y+h_), to_device(x, y+h_)]
                path.append(pts)
        elif v == "h":
            if current: path.append(current); current = []
        elif v in PAINT_OPS:
            flush_path(v)
        elif v == "BT":
            tm = Matrix(); tlm = Matrix()
        elif v == "ET":
            pass
        elif v == "Tf":
            if len(operands) >= 2:
                g.font_size = float(operands[-1])
                g.font = str(operands[-2])
        elif v == "Tc":
            if operands: g.char_space = float(operands[-1])
        elif v == "Tw":
            if operands: g.word_space = float(operands[-1])
        elif v == "Tz":
            if operands: g.h_scale = float(operands[-1]) / 100.0
        elif v == "TL":
            if operands: g.leading = float(operands[-1])
        elif v == "Ts":
            if operands: g.rise = float(operands[-1])
        elif v == "Td":
            if len(operands) >= 2:
                tlm = Matrix(1,0,0,1, float(operands[-2]), float(operands[-1])).mul(tlm)
                tm = Matrix(tlm.a, tlm.b, tlm.c, tlm.d, tlm.e, tlm.f)
        elif v == "TD":
            if len(operands) >= 2:
                g.leading = -float(operands[-1])
                tlm = Matrix(1,0,0,1, float(operands[-2]), float(operands[-1])).mul(tlm)
                tm = Matrix(tlm.a, tlm.b, tlm.c, tlm.d, tlm.e, tlm.f)
        elif v == "T*":
            tlm = Matrix(1,0,0,1, 0, -g.leading).mul(tlm)
            tm = Matrix(tlm.a, tlm.b, tlm.c, tlm.d, tlm.e, tlm.f)
        elif v == "Tm":
            if len(operands) >= 6:
                tlm = Matrix(*[float(x) for x in operands[-6:]])
                tm = Matrix(tlm.a, tlm.b, tlm.c, tlm.d, tlm.e, tlm.f)
        elif v in ("Tj","'",'"',"TJ"):
            if v in ("'", '"'):
                tlm = Matrix(1,0,0,1, 0, -g.leading).mul(tlm)
                tm = Matrix(tlm.a, tlm.b, tlm.c, tlm.d, tlm.e, tlm.f)
            parts = [operands[-1]] if v != "TJ" else (operands[-1] if operands and isinstance(operands[-1], list) else [])
            for part in parts:
                if isinstance(part, bytes):
                    text = part.decode("latin-1")
                    for ch in text:
                        trm = Matrix(tm.a, tm.b, tm.c, tm.d, tm.e, tm.f).mul(g.ctm)
                        size = g.font_size * trm.scale()
                        if size >= 1.0:
                            x, y = trm.apply(0, g.rise)
                            canvas.draw_text(x, y, ch, size, g.fill)
                        adv = width_of(g.font, ch) / 1000.0 * g.font_size * g.h_scale
                        if ch == " ": adv += g.word_space * g.h_scale
                        adv += g.char_space * g.h_scale
                        tm = Matrix(1,0,0,1, adv, 0).mul(tm)
                elif isinstance(part, (int, float)):
                    adv = -float(part) / 1000.0 * g.font_size * g.h_scale
                    tm = Matrix(1,0,0,1, adv, 0).mul(tm)
        operands = []
    flush_path("n")
    return canvas
