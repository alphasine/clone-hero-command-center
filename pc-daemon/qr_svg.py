"""Pure Python stdlib ISO/IEC 18004 QR Code encoder -> SVG (Byte mode, ECC Level M, Versions 1-10).

Zero third-party dependencies so the PC Bridge Daemon can render scannable QR codes 100% offline.
"""

from __future__ import annotations

# (total_codewords, ec_codewords_per_block, num_blocks_g1, data_cw_g1, num_blocks_g2, data_cw_g2)
# ISO/IEC 18004 Table 9 for Error Correction Level M, Versions 1..10
_VERSION_TABLE_M: dict[int, tuple[int, int, int, int, int, int]] = {
    1:  (26,  10, 1, 16, 0, 0),
    2:  (44,  16, 1, 28, 0, 0),
    3:  (70,  26, 1, 44, 0, 0),
    4:  (100, 18, 2, 32, 0, 0),
    5:  (134, 24, 2, 43, 0, 0),
    6:  (172, 16, 4, 27, 0, 0),
    7:  (196, 18, 4, 31, 0, 0),
    8:  (242, 22, 2, 38, 2, 39),
    9:  (292, 22, 3, 36, 2, 37),
    10: (346, 26, 4, 43, 1, 44),
}

# Alignment pattern center coordinates for Versions 1..10 (ISO/IEC 18004 Annex E)
_ALIGNMENT_POSITIONS: dict[int, list[int]] = {
    1:  [],
    2:  [6, 18],
    3:  [6, 22],
    4:  [6, 26],
    5:  [6, 30],
    6:  [6, 34],
    7:  [6, 22, 38],
    8:  [6, 24, 42],
    9:  [6, 26, 46],
    10: [6, 28, 50],
}

# Precomputed 15-bit format strings for ECC Level M (00) and masks 0..7 (with XOR 0x5412)
_FORMAT_STRINGS_M: list[int] = [
    0x5412,  # mask 0
    0x5125,  # mask 1
    0x5E7C,  # mask 2
    0x5B4B,  # mask 3
    0x45F9,  # mask 4
    0x40CE,  # mask 5
    0x4F97,  # mask 6
    0x4AA0,  # mask 7
]

# Precomputed 18-bit version info strings for Versions 7..10
_VERSION_STRINGS: dict[int, int] = {
    7:  0x07C94,
    8:  0x085BC,
    9:  0x09A99,
    10: 0x0A4D3,
}

# GF(256) tables with primitive polynomial 0x11D
_GF_EXP = [0] * 512
_GF_LOG = [0] * 256
_x = 1
for _i in range(255):
    _GF_EXP[_i] = _x
    _GF_LOG[_x] = _i
    _x <<= 1
    if _x & 0x100:
        _x ^= 0x11D
for _i in range(255, 512):
    _GF_EXP[_i] = _GF_EXP[_i - 255]


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _GF_EXP[_GF_LOG[a] + _GF_LOG[b]]


def _rs_generator(degree: int) -> list[int]:
    poly = [1]
    for i in range(degree):
        nxt = [0] * (len(poly) + 1)
        root = _GF_EXP[i]
        for j, coef in enumerate(poly):
            nxt[j] ^= coef
            nxt[j + 1] ^= _gf_mul(coef, root)
        poly = nxt
    return poly


def _rs_encode(data: list[int], ec_count: int) -> list[int]:
    gen = _rs_generator(ec_count)
    rem = list(data) + [0] * ec_count
    for i in range(len(data)):
        factor = rem[i]
        if factor != 0:
            for j in range(1, len(gen)):
                rem[i + j] ^= _gf_mul(gen[j], factor)
    return rem[len(data):]


def _choose_version(byte_len: int) -> int:
    for v in range(1, 11):
        _, _, b1, d1, b2, d2 = _VERSION_TABLE_M[v]
        total_data_cw = b1 * d1 + b2 * d2
        count_bits = 8 if v <= 9 else 16
        # 4 mode bits + count_bits + 8*byte_len must fit in total_data_cw * 8
        if 4 + count_bits + byte_len * 8 <= total_data_cw * 8:
            return v
    raise ValueError(f"Payload too long for QR v1-10 ECC M ({byte_len} bytes)")


def _encode_data_codewords(payload: bytes, version: int) -> list[int]:
    _, _, b1, d1, b2, d2 = _VERSION_TABLE_M[version]
    total_data_cw = b1 * d1 + b2 * d2
    bits: list[int] = []

    def push_bits(val: int, length: int) -> None:
        for shift in range(length - 1, -1, -1):
            bits.append((val >> shift) & 1)

    # Byte mode indicator = 0100
    push_bits(0b0100, 4)
    count_bits = 8 if version <= 9 else 16
    push_bits(len(payload), count_bits)
    for b in payload:
        push_bits(b, 8)

    max_bits = total_data_cw * 8
    # Terminator (up to 4 zero bits)
    term = min(4, max_bits - len(bits))
    push_bits(0, term)
    # Pad to byte boundary
    while len(bits) % 8 != 0:
        bits.append(0)

    codewords: list[int] = []
    for i in range(0, len(bits), 8):
        val = 0
        for bit in bits[i:i + 8]:
            val = (val << 1) | bit
        codewords.append(val)

    pad_bytes = (0xEC, 0x11)
    pad_idx = 0
    while len(codewords) < total_data_cw:
        codewords.append(pad_bytes[pad_idx])
        pad_idx ^= 1
    return codewords


def _interleave_blocks(data_cw: list[int], version: int) -> list[int]:
    _, ec_per_block, b1, d1, b2, d2 = _VERSION_TABLE_M[version]
    data_blocks: list[list[int]] = []
    ec_blocks: list[list[int]] = []
    offset = 0
    for _ in range(b1):
        blk = data_cw[offset:offset + d1]
        offset += d1
        data_blocks.append(blk)
        ec_blocks.append(_rs_encode(blk, ec_per_block))
    for _ in range(b2):
        blk = data_cw[offset:offset + d2]
        offset += d2
        data_blocks.append(blk)
        ec_blocks.append(_rs_encode(blk, ec_per_block))

    result: list[int] = []
    max_data = max(d1, d2)
    for i in range(max_data):
        for blk in data_blocks:
            if i < len(blk):
                result.append(blk[i])
    for i in range(ec_per_block):
        for blk in ec_blocks:
            result.append(blk[i])
    return result


def _place_finder(grid: list[list[int]], is_func: list[list[bool]], top: int, left: int) -> None:
    size = len(grid)
    for r in range(-1, 8):
        for c in range(-1, 8):
            rr, cc = top + r, left + c
            if 0 <= rr < size and 0 <= cc < size:
                if 0 <= r <= 6 and 0 <= c <= 6:
                    dark = (
                        r in (0, 6)
                        or c in (0, 6)
                        or (2 <= r <= 4 and 2 <= c <= 4)
                    )
                    grid[rr][cc] = 1 if dark else 0
                else:
                    grid[rr][cc] = 0
                is_func[rr][cc] = True


def _place_alignment(grid: list[list[int]], is_func: list[list[bool]], cr: int, cc: int) -> None:
    for r in range(-2, 3):
        for c in range(-2, 3):
            dark = max(abs(r), abs(c)) != 1
            grid[cr + r][cc + c] = 1 if dark else 0
            is_func[cr + r][cc + c] = True


def _build_base_matrix(version: int) -> tuple[list[list[int]], list[list[bool]]]:
    size = 17 + 4 * version
    grid = [[0] * size for _ in range(size)]
    is_func = [[False] * size for _ in range(size)]

    # Finder patterns + separators
    _place_finder(grid, is_func, 0, 0)
    _place_finder(grid, is_func, 0, size - 7)
    _place_finder(grid, is_func, size - 7, 0)

    # Alignment patterns
    centers = _ALIGNMENT_POSITIONS[version]
    for r in centers:
        for c in centers:
            if not is_func[r][c]:
                _place_alignment(grid, is_func, r, c)

    # Timing patterns
    for i in range(8, size - 8):
        val = 1 if (i % 2 == 0) else 0
        if not is_func[6][i]:
            grid[6][i] = val
            is_func[6][i] = True
        if not is_func[i][6]:
            grid[i][6] = val
            is_func[i][6] = True

    # Dark module
    grid[size - 8][8] = 1
    is_func[size - 8][8] = True

    # Reserve format info areas
    for i in range(9):
        if i != 6:
            is_func[8][i] = True
            is_func[i][8] = True
    for i in range(size - 8, size):
        is_func[8][i] = True
        is_func[i][8] = True

    # Reserve + place version info (versions >= 7)
    if version >= 7:
        vbits = _VERSION_STRINGS[version]
        for i in range(18):
            bit = (vbits >> i) & 1
            r = i // 3
            c = size - 11 + (i % 3)
            grid[r][c] = bit
            is_func[r][c] = True
            grid[c][r] = bit
            is_func[c][r] = True

    return grid, is_func


def _place_data(grid: list[list[int]], is_func: list[list[bool]], codewords: list[int]) -> None:
    size = len(grid)
    bit_stream: list[int] = []
    for cw in codewords:
        for shift in range(7, -1, -1):
            bit_stream.append((cw >> shift) & 1)

    idx = 0
    col = size - 1
    going_up = True
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if going_up else range(size)
        for r in rows:
            for dc in (0, -1):
                c = col + dc
                if not is_func[r][c]:
                    grid[r][c] = bit_stream[idx] if idx < len(bit_stream) else 0
                    idx += 1
        col -= 2
        going_up = not going_up


def _mask_cond(mask: int, r: int, c: int) -> bool:
    if mask == 0:
        return (r + c) % 2 == 0
    if mask == 1:
        return r % 2 == 0
    if mask == 2:
        return c % 3 == 0
    if mask == 3:
        return (r + c) % 3 == 0
    if mask == 4:
        return ((r // 2) + (c // 3)) % 2 == 0
    if mask == 5:
        return ((r * c) % 2) + ((r * c) % 3) == 0
    if mask == 6:
        return (((r * c) % 2) + ((r * c) % 3)) % 2 == 0
    return (((r + c) % 2) + ((r * c) % 3)) % 2 == 0


def _apply_format(grid: list[list[int]], mask: int) -> None:
    size = len(grid)
    fmt = _FORMAT_STRINGS_M[mask]
    # Bits 14 down to 0
    bits = [(fmt >> i) & 1 for i in range(15)]
    # Top-left around finder
    coords1 = [
        (8, 0), (8, 1), (8, 2), (8, 3), (8, 4), (8, 5), (8, 7), (8, 8),
        (7, 8), (5, 8), (4, 8), (3, 8), (2, 8), (1, 8), (0, 8),
    ]
    # Bottom-left & top-right
    coords2 = [
        (size - 1, 8), (size - 2, 8), (size - 3, 8), (size - 4, 8),
        (size - 5, 8), (size - 6, 8), (size - 7, 8),
        (8, size - 8), (8, size - 7), (8, size - 6), (8, size - 5),
        (8, size - 4), (8, size - 3), (8, size - 2), (8, size - 1),
    ]
    for i in range(15):
        # bit 14 is placed first at coords1[0] and coords2[0]
        bit = bits[14 - i]
        r1, c1 = coords1[i]
        r2, c2 = coords2[i]
        grid[r1][c1] = bit
        grid[r2][c2] = bit


def _penalty(grid: list[list[int]]) -> int:
    size = len(grid)
    score = 0
    # Rule 1: adjacent modules in row/col
    for r in range(size):
        run_color = grid[r][0]
        run_len = 1
        for c in range(1, size):
            if grid[r][c] == run_color:
                run_len += 1
            else:
                if run_len >= 5:
                    score += 3 + (run_len - 5)
                run_color = grid[r][c]
                run_len = 1
        if run_len >= 5:
            score += 3 + (run_len - 5)
    for c in range(size):
        run_color = grid[0][c]
        run_len = 1
        for r in range(1, size):
            if grid[r][c] == run_color:
                run_len += 1
            else:
                if run_len >= 5:
                    score += 3 + (run_len - 5)
                run_color = grid[r][c]
                run_len = 1
        if run_len >= 5:
            score += 3 + (run_len - 5)
    # Rule 2: 2x2 blocks
    for r in range(size - 1):
        for c in range(size - 1):
            v = grid[r][c]
            if v == grid[r][c + 1] == grid[r + 1][c] == grid[r + 1][c + 1]:
                score += 3
    # Rule 4: dark ratio balance
    dark = sum(sum(row) for row in grid)
    total = size * size
    pct = (dark * 100) / total
    score += int(abs(pct - 50) // 5) * 10
    return score


def encode_qr_matrix(text: str) -> list[list[int]]:
    """Return a 2D matrix of 0 (light) and 1 (dark) modules for text."""
    payload = text.encode("utf-8")
    version = _choose_version(len(payload))
    data_cw = _encode_data_codewords(payload, version)
    final_cw = _interleave_blocks(data_cw, version)
    base_grid, is_func = _build_base_matrix(version)
    _place_data(base_grid, is_func, final_cw)

    size = len(base_grid)
    best_grid: list[list[int]] | None = None
    best_score = 10**9

    for mask in range(8):
        cand = [row[:] for row in base_grid]
        for r in range(size):
            for c in range(size):
                if not is_func[r][c] and _mask_cond(mask, r, c):
                    cand[r][c] ^= 1
        _apply_format(cand, mask)
        sc = _penalty(cand)
        if sc < best_score:
            best_score = sc
            best_grid = cand

    assert best_grid is not None
    return best_grid


def qr_to_svg(text: str, quiet_zone: int = 4, module_px: int = 8) -> str:
    """Render text as a self-contained SVG QR code string."""
    matrix = encode_qr_matrix(text)
    size = len(matrix)
    total_modules = size + 2 * quiet_zone
    px_size = total_modules * module_px

    rects: list[str] = []
    for r, row in enumerate(matrix):
        c = 0
        while c < size:
            if row[c]:
                start = c
                while c < size and row[c]:
                    c += 1
                x = (start + quiet_zone) * module_px
                y = (r + quiet_zone) * module_px
                w = (c - start) * module_px
                rects.append(f'<rect x="{x}" y="{y}" width="{w}" height="{module_px}"/>')
            else:
                c += 1

    path_body = "".join(rects)
    return (
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {px_size} {px_size}" '
        f'width="{px_size}" height="{px_size}" shape-rendering="crispEdges" role="img" '
        f'aria-label="QR code">'
        f'<rect width="100%" height="100%" fill="#ffffff"/>'
        f'<g fill="#0b0f17">{path_body}</g>'
        f'</svg>'
    )
