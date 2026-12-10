package plot

import (
	"fmt"
	"image"
	"image/color"
	"image/draw"
	"image/png"
	"math"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"cloview/netledgerd/internal/ledger"
)

// RenderRequest matches cloview.bridge.plot's plot/render JSON-RPC parameters.
type RenderRequest struct {
	Plot    string         `json:"plot"`
	Width   int            `json:"width"`
	Height  int            `json:"height"`
	Scale   int            `json:"scale"`
	Format  string         `json:"format"`
	Tag     string         `json:"tag"`
	Options map[string]any `json:"options"`
	Spec    map[string]any `json:"spec"`
}

// BBox represents logical 1x pixel bounds for cloview.core.plot hit-testing.
type BBox struct {
	Left   float64 `json:"left"`
	Right  float64 `json:"right"`
	Top    float64 `json:"top"`
	Bottom float64 `json:"bottom"`
}

// AxisTick represents a single tick position and text label on an axis.
type AxisTick struct {
	Pos   float64 `json:"pos"`
	Label string  `json:"label"`
}

// AxisSpec describes discrete or continuous axis metadata in a coordmap.
type AxisSpec struct {
	Kind  string     `json:"kind"`
	Ticks []AxisTick `json:"ticks"`
}

// CoordItem describes a clickable/hoverable bar in a cloview.core.plot coordmap.
type CoordItem struct {
	Index int     `json:"index"`
	Kind  string  `json:"kind"`
	X     float64 `json:"x"`
	Y     float64 `json:"y"`
	XMin  float64 `json:"xmin"`
	XMax  float64 `json:"xmax"`
	YMin  float64 `json:"ymin"`
	YMax  float64 `json:"ymax"`
	BBox  BBox    `json:"bbox"`
	Label string  `json:"label"`
}

// CoordPanel describes a single plot panel in logical 1x pixels.
type CoordPanel struct {
	Panel  int                `json:"panel"`
	BBox   BBox               `json:"bbox"`
	Domain map[string][]float64 `json:"domain"`
	Axes   map[string]AxisSpec  `json:"axes"`
	Items  []CoordItem        `json:"items"`
}

// Coordmap matches cloview.core.plot's exact schema.
type Coordmap struct {
	Width  int          `json:"width"`
	Height int          `json:"height"`
	Panels []CoordPanel `json:"panels"`
}

// RenderResult is returned by plot/render to cloview.bridge.plot.
type RenderResult struct {
	Path     string   `json:"path"`
	WidthPx  int      `json:"width_px"`
	HeightPx int      `json:"height_px"`
	Format   string   `json:"format"`
	Ms       int64    `json:"ms"`
	Coordmap Coordmap `json:"coordmap"`
}

type chartPalette struct {
	bg        color.RGBA
	panelBg   color.RGBA
	fg        color.RGBA
	muted     color.RGBA
	grid      color.RGBA
	border    color.RGBA
	gradeCols map[string]color.RGBA
	highlight color.RGBA
}

func resolvePalette(dark bool) chartPalette {
	if dark {
		return chartPalette{
			bg:        color.RGBA{13, 17, 23, 255},
			panelBg:   color.RGBA{22, 27, 34, 255},
			fg:        color.RGBA{230, 237, 243, 255},
			muted:     color.RGBA{139, 148, 158, 255},
			grid:      color.RGBA{48, 54, 61, 255},
			border:    color.RGBA{68, 76, 86, 255},
			highlight: color.RGBA{88, 166, 255, 255},
			gradeCols: map[string]color.RGBA{
				"A": {46, 160, 67, 255},
				"B": {56, 139, 253, 255},
				"C": {210, 153, 34, 255},
				"D": {219, 109, 40, 255},
				"F": {248, 81, 73, 255},
			},
		}
	}
	return chartPalette{
		bg:        color.RGBA{255, 255, 255, 255},
		panelBg:   color.RGBA{246, 248, 250, 255},
		fg:        color.RGBA{31, 35, 40, 255},
		muted:     color.RGBA{101, 109, 118, 255},
		grid:      color.RGBA{216, 222, 228, 255},
		border:    color.RGBA{175, 184, 193, 255},
		highlight: color.RGBA{9, 105, 218, 255},
		gradeCols: map[string]color.RGBA{
			"A": {26, 127, 55, 255},
			"B": {9, 105, 218, 255},
			"C": {154, 103, 0, 255},
			"D": {188, 76, 0, 255},
			"F": {207, 34, 46, 255},
		},
	}
}

// Render generates a 2x high-DPI PNG chart ("grade_bars" or "rtt_top_domains") + 1:1 coordmap.
func Render(outDir string, records []ledger.DomainRecord, req RenderRequest) (*RenderResult, error) {
	t0 := time.Now()
	if err := os.MkdirAll(outDir, 0o755); err != nil {
		return nil, err
	}
	w := req.Width
	if w <= 0 {
		w = 460
	}
	h := req.Height
	if h <= 0 {
		h = 220
	}
	sc := req.Scale
	if sc <= 0 {
		sc = 2
	}

	plotName := strings.TrimSpace(req.Plot)
	if plotName == "" && req.Spec != nil {
		if k, ok := req.Spec["kind"].(string); ok {
			plotName = k
		}
	}
	if plotName == "" {
		plotName = "grade_bars"
	}

	dark := false
	selectedGrade := ""
	if req.Options != nil {
		if th, ok := req.Options["theme"].(string); ok && strings.EqualFold(th, "dark") {
			dark = true
		}
		if sg, ok := req.Options["selected_grade"].(string); ok {
			selectedGrade = strings.ToUpper(strings.TrimSpace(sg))
		}
	}

	pal := resolvePalette(dark)
	img := image.NewRGBA(image.Rect(0, 0, w*sc, h*sc))
	fillRect(img, 0, 0, w*sc, h*sc, pal.bg)

	var cm Coordmap
	switch plotName {
	case "grade_bars", "grade-and-timeline":
		cm = drawGradeBars(img, w, h, sc, pal, records, selectedGrade)
	case "rtt_top_domains":
		cm = drawTopSlowDomains(img, w, h, sc, pal, records, selectedGrade)
	default:
		return nil, fmt.Errorf("unknown plot %q (expected grade_bars or rtt_top_domains)", plotName)
	}

	tag := strings.TrimSpace(req.Tag)
	if tag == "" {
		tag = fmt.Sprintf("%s-%d", plotName, time.Now().UnixNano())
	}
	safeTag := strings.Map(func(r rune) rune {
		if (r >= 'a' && r <= 'z') || (r >= 'A' && r <= 'Z') || (r >= '0' && r <= '9') || r == '-' || r == '_' {
			return r
		}
		return '_'
	}, tag)
	pngPath := filepath.Join(outDir, "netledger-"+safeTag+".png")

	var f *os.File
	var err error
	f, err = os.Create(pngPath)
	if err != nil {
		return nil, err
	}
	if err := png.Encode(f, img); err != nil {
		_ = f.Close()
		return nil, err
	}
	if err := f.Close(); err != nil {
		return nil, err
	}

	ms := time.Since(t0).Milliseconds()
	if ms < 1 {
		ms = 1
	}
	return &RenderResult{
		Path:     pngPath,
		WidthPx:  w * sc,
		HeightPx: h * sc,
		Format:   "png",
		Ms:       ms,
		Coordmap: cm,
	}, nil
}

func drawGradeBars(img *image.RGBA, w, h, sc int, pal chartPalette, records []ledger.DomainRecord, selectedGrade string) Coordmap {
	left, right := 46.0, float64(w-16)
	top, bottom := 30.0, float64(h-34)

	fillRect(img, int(left)*sc, int(top)*sc, int(right)*sc, int(bottom)*sc, pal.panelBg)
	strokeRect(img, int(left)*sc, int(top)*sc, int(right)*sc, int(bottom)*sc, sc, pal.border)

	drawText(img, int(left)*sc, 9*sc, sc, "A-F LATENCY GRADE DISTRIBUTION (CLICK BAR TO FILTER)", pal.fg)

	grades := []string{"A", "B", "C", "D", "F"}
	counts := map[string]int{"A": 0, "B": 0, "C": 0, "D": 0, "F": 0}
	for _, r := range records {
		g := strings.ToUpper(strings.TrimSpace(r.LastGrade))
		if _, ok := counts[g]; ok {
			counts[g]++
		}
	}
	maxCount := 4
	for _, g := range grades {
		if counts[g] > maxCount {
			maxCount = counts[g]
		}
	}
	yTop := float64(maxCount) * 1.18
	if yTop < 5 {
		yTop = 5
	}

	xMin, xMax := 0.4, 5.6
	mapX := func(xv float64) float64 {
		return left + ((xv-xMin)/(xMax-xMin))*(right-left)
	}
	mapY := func(yv float64) float64 {
		return bottom - (yv/yTop)*(bottom-top)
	}

	// Horizontal Y grid lines & ticks
	yTicks := make([]AxisTick, 0, 4)
	step := int(math.Max(1, math.Ceil(float64(maxCount)/4.0)))
	for yv := 0; float64(yv) <= yTop; yv += step {
		py := mapY(float64(yv))
		fillRect(img, int(left)*sc, int(py)*sc, int(right)*sc, int(py)*sc+maxInt(1, sc/2), pal.grid)
		lbl := strconv.Itoa(yv)
		drawText(img, int(left)*sc-(len(lbl)*6+6)*sc, int(py)*sc-3*sc, sc, lbl, pal.muted)
		yTicks = append(yTicks, AxisTick{Pos: float64(yv), Label: lbl})
	}

	xTicks := make([]AxisTick, 0, len(grades))
	items := make([]CoordItem, 0, len(grades))
	subLabels := map[string]string{
		"A": "A <80ms",
		"B": "B <=250",
		"C": "C <=800",
		"D": "D <=2.5s",
		"F": "F FAIL",
	}

	for idx, g := range grades {
		pos := float64(idx + 1)
		cnt := counts[g]
		bx0 := mapX(pos - 0.32)
		bx1 := mapX(pos + 0.32)
		by1 := mapY(0)
		by0 := mapY(float64(cnt))
		if by1-by0 < 3.0 && cnt > 0 {
			by0 = by1 - 3.0
		}
		barCol := pal.gradeCols[g]
		if selectedGrade != "" && selectedGrade != "ALL" && selectedGrade != g {
			barCol = blendColor(barCol, pal.panelBg, 0.58)
		}
		if cnt > 0 {
			fillRect(img, int(bx0)*sc, int(by0)*sc, int(bx1)*sc, int(by1)*sc, barCol)
		} else {
			fillRect(img, int(bx0)*sc, int(by1-2)*sc, int(bx1)*sc, int(by1)*sc, pal.grid)
		}
		if selectedGrade == g {
			strokeRect(img, int(bx0)*sc-sc, int(by0)*sc-sc, int(bx1)*sc+sc, int(by1)*sc, 2*sc, pal.fg)
		}

		cntStr := strconv.Itoa(cnt)
		cx := int((bx0+bx1)/2.0)*sc - (len(cntStr)*6*sc)/2
		drawText(img, cx, int(by0)*sc-10*sc, sc, cntStr, pal.fg)

		xl := subLabels[g]
		lx := int((bx0+bx1)/2.0)*sc - (len(xl)*6*sc)/2
		drawText(img, lx, int(bottom)*sc+8*sc, sc, xl, pal.fg)

		hitTop := by0
		if cnt == 0 {
			hitTop = top + (bottom-top)*0.65
		}
		xTicks = append(xTicks, AxisTick{Pos: pos, Label: g})
		items = append(items, CoordItem{
			Index: idx + 1,
			Kind:  "bar",
			X:     pos,
			Y:     float64(cnt),
			XMin:  pos - 0.32,
			XMax:  pos + 0.32,
			YMin:  0,
			YMax:  float64(cnt),
			BBox: BBox{
				Left:   math.Round(bx0*10) / 10,
				Right:  math.Round(bx1*10) / 10,
				Top:    math.Round(hitTop*10) / 10,
				Bottom: math.Round(by1*10) / 10,
			},
			Label: g,
		})
	}

	return Coordmap{
		Width:  w,
		Height: h,
		Panels: []CoordPanel{
			{
				Panel:  1,
				BBox:   BBox{Left: left, Right: right, Top: top, Bottom: bottom},
				Domain: map[string][]float64{"x": {xMin, xMax}, "y": {0, yTop}},
				Axes: map[string]AxisSpec{
					"x": {Kind: "discrete", Ticks: xTicks},
					"y": {Kind: "continuous", Ticks: yTicks},
				},
				Items: items,
			},
		},
	}
}

func drawTopSlowDomains(img *image.RGBA, w, h, sc int, pal chartPalette, records []ledger.DomainRecord, selectedGrade string) Coordmap {
	left, right := 54.0, float64(w-16)
	top, bottom := 30.0, float64(h-36)

	fillRect(img, int(left)*sc, int(top)*sc, int(right)*sc, int(bottom)*sc, pal.panelBg)
	strokeRect(img, int(left)*sc, int(top)*sc, int(right)*sc, int(bottom)*sc, sc, pal.border)

	drawText(img, int(left)*sc, 9*sc, sc, "SLOWEST DOMAINS RTT / TIMEOUT CEILING (MS)", pal.fg)

	filtered := make([]ledger.DomainRecord, 0, len(records))
	for _, r := range records {
		if selectedGrade != "" && selectedGrade != "ALL" && !strings.EqualFold(r.LastGrade, selectedGrade) {
			continue
		}
		filtered = append(filtered, r)
	}
	if len(filtered) == 0 {
		filtered = append(filtered, records...)
	}

	displayRTT := func(r ledger.DomainRecord) int {
		if r.LastRTTMs < 0 {
			if r.WorstRTTMs > 2600 {
				return r.WorstRTTMs
			}
			return 3000
		}
		return r.LastRTTMs
	}

	sort.Slice(filtered, func(i, j int) bool {
		di, dj := displayRTT(filtered[i]), displayRTT(filtered[j])
		if di != dj {
			return di > dj
		}
		return filtered[i].Domain < filtered[j].Domain
	})
	if len(filtered) > 7 {
		filtered = filtered[:7]
	}

	maxRTT := 1000
	for _, r := range filtered {
		if v := displayRTT(r); v > maxRTT {
			maxRTT = v
		}
	}
	yTop := float64(maxRTT) * 1.15
	n := len(filtered)
	if n == 0 {
		n = 1
	}
	xMin, xMax := 0.4, float64(n)+0.6
	mapX := func(xv float64) float64 {
		return left + ((xv-xMin)/(xMax-xMin))*(right-left)
	}
	mapY := func(yv float64) float64 {
		return bottom - (yv/yTop)*(bottom-top)
	}

	// Threshold guide lines (800ms D threshold, 2500ms F threshold)
	yTicks := []AxisTick{{Pos: 0, Label: "0"}}
	for _, th := range []int{250, 800, 1600, 2500} {
		if float64(th) <= yTop {
			py := mapY(float64(th))
			col := pal.grid
			if th == 800 || th == 2500 {
				col = blendColor(pal.gradeCols["D"], pal.grid, 0.5)
			}
			fillRect(img, int(left)*sc, int(py)*sc, int(right)*sc, int(py)*sc+maxInt(1, sc/2), col)
			lbl := strconv.Itoa(th)
			drawText(img, int(left)*sc-(len(lbl)*6+6)*sc, int(py)*sc-3*sc, sc, lbl, pal.muted)
			yTicks = append(yTicks, AxisTick{Pos: float64(th), Label: lbl})
		}
	}

	xTicks := make([]AxisTick, 0, len(filtered))
	items := make([]CoordItem, 0, len(filtered))

	for idx, r := range filtered {
		pos := float64(idx + 1)
		val := displayRTT(r)
		bx0 := mapX(pos - 0.30)
		bx1 := mapX(pos + 0.30)
		by1 := mapY(0)
		by0 := mapY(float64(val))
		if by1-by0 < 3.0 {
			by0 = by1 - 3.0
		}
		col, ok := pal.gradeCols[r.LastGrade]
		if !ok {
			col = pal.highlight
		}
		fillRect(img, int(bx0)*sc, int(by0)*sc, int(bx1)*sc, int(by1)*sc, col)

		valStr := strconv.Itoa(r.LastRTTMs)
		if r.LastRTTMs < 0 {
			valStr = "FAIL"
		}
		cx := int((bx0+bx1)/2.0)*sc - (len(valStr)*6*sc)/2
		drawText(img, cx, int(by0)*sc-10*sc, sc, valStr, pal.fg)

		shortDom := shortenDomainLabel(r.Domain, 9)
		lx := int((bx0+bx1)/2.0)*sc - (len(shortDom)*6*sc)/2
		drawText(img, lx, int(bottom)*sc+8*sc, sc, shortDom, pal.fg)

		xTicks = append(xTicks, AxisTick{Pos: pos, Label: r.Domain})
		items = append(items, CoordItem{
			Index: idx + 1,
			Kind:  "bar",
			X:     pos,
			Y:     float64(val),
			XMin:  pos - 0.30,
			XMax:  pos + 0.30,
			YMin:  0,
			YMax:  float64(val),
			BBox: BBox{
				Left:   math.Round(bx0*10) / 10,
				Right:  math.Round(bx1*10) / 10,
				Top:    math.Round(by0*10) / 10,
				Bottom: math.Round(by1*10) / 10,
			},
			Label: r.Domain,
		})
	}

	return Coordmap{
		Width:  w,
		Height: h,
		Panels: []CoordPanel{
			{
				Panel:  1,
				BBox:   BBox{Left: left, Right: right, Top: top, Bottom: bottom},
				Domain: map[string][]float64{"x": {xMin, xMax}, "y": {0, yTop}},
				Axes: map[string]AxisSpec{
					"x": {Kind: "discrete", Ticks: xTicks},
					"y": {Kind: "continuous", Ticks: yTicks},
				},
				Items: items,
			},
		},
	}
}

func shortenDomainLabel(dom string, maxChars int) string {
	d := ledger.EffectiveTLDPlusOne(dom)
	if idx := strings.IndexByte(d, '.'); idx > 0 {
		d = d[:idx]
	}
	if len(d) > maxChars {
		return d[:maxChars]
	}
	return d
}

func maxInt(a, b int) int {
	if a > b {
		return a
	}
	return b
}

func blendColor(a, b color.RGBA, t float64) color.RGBA {
	inv := 1.0 - t
	return color.RGBA{
		R: uint8(float64(a.R)*inv + float64(b.R)*t),
		G: uint8(float64(a.G)*inv + float64(b.G)*t),
		B: uint8(float64(a.B)*inv + float64(b.B)*t),
		A: 255,
	}
}

func fillRect(img *image.RGBA, x0, y0, x1, y1 int, col color.RGBA) {
	if x0 > x1 {
		x0, x1 = x1, x0
	}
	if y0 > y1 {
		y0, y1 = y1, y0
	}
	r := image.Rect(x0, y0, x1, y1).Intersect(img.Bounds())
	if !r.Empty() {
		draw.Draw(img, r, &image.Uniform{C: col}, image.Point{}, draw.Src)
	}
}

func strokeRect(img *image.RGBA, x0, y0, x1, y1, w int, col color.RGBA) {
	fillRect(img, x0, y0, x1, y0+w, col)
	fillRect(img, x0, y1-w, x1, y1, col)
	fillRect(img, x0, y0, x0+w, y1, col)
	fillRect(img, x1-w, y0, x1, y1, col)
}

// Compact 5x7 uppercase/digit/symbol bitmap font (each row is 5 bits, MSB on left).
var font5x7 = map[byte][7]uint8{
	' ': {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00},
	'-': {0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00},
	'.': {0x00, 0x00, 0x00, 0x00, 0x00, 0x0C, 0x0C},
	':': {0x00, 0x0C, 0x0C, 0x00, 0x0C, 0x0C, 0x00},
	'/': {0x01, 0x02, 0x04, 0x08, 0x10, 0x00, 0x00},
	'(': {0x06, 0x08, 0x10, 0x10, 0x10, 0x08, 0x06},
	')': {0x0C, 0x02, 0x01, 0x01, 0x01, 0x02, 0x0C},
	'<': {0x02, 0x04, 0x08, 0x10, 0x08, 0x04, 0x02},
	'>': {0x08, 0x04, 0x02, 0x01, 0x02, 0x04, 0x08},
	'=': {0x00, 0x00, 0x1F, 0x00, 0x1F, 0x00, 0x00},
	'[': {0x0E, 0x08, 0x08, 0x08, 0x08, 0x08, 0x0E},
	']': {0x0E, 0x02, 0x02, 0x02, 0x02, 0x02, 0x0E},
	'_': {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x1F},
	'0': {0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E},
	'1': {0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E},
	'2': {0x0E, 0x11, 0x01, 0x06, 0x08, 0x10, 0x1F},
	'3': {0x1F, 0x02, 0x04, 0x06, 0x01, 0x11, 0x0E},
	'4': {0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02},
	'5': {0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E},
	'6': {0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E},
	'7': {0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08},
	'8': {0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E},
	'9': {0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C},
	'A': {0x0E, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11},
	'B': {0x1E, 0x11, 0x11, 0x1E, 0x11, 0x11, 0x1E},
	'C': {0x0E, 0x11, 0x10, 0x10, 0x10, 0x11, 0x0E},
	'D': {0x1C, 0x12, 0x11, 0x11, 0x11, 0x12, 0x1C},
	'E': {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x1F},
	'F': {0x1F, 0x10, 0x10, 0x1E, 0x10, 0x10, 0x10},
	'G': {0x0E, 0x11, 0x10, 0x17, 0x11, 0x11, 0x0F},
	'H': {0x11, 0x11, 0x11, 0x1F, 0x11, 0x11, 0x11},
	'I': {0x0E, 0x04, 0x04, 0x04, 0x04, 0x04, 0x0E},
	'J': {0x07, 0x02, 0x02, 0x02, 0x12, 0x12, 0x0C},
	'K': {0x11, 0x12, 0x14, 0x18, 0x14, 0x12, 0x11},
	'L': {0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x1F},
	'M': {0x11, 0x1B, 0x15, 0x15, 0x11, 0x11, 0x11},
	'N': {0x11, 0x19, 0x15, 0x13, 0x11, 0x11, 0x11},
	'O': {0x0E, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E},
	'P': {0x1E, 0x11, 0x11, 0x1E, 0x10, 0x10, 0x10},
	'Q': {0x0E, 0x11, 0x11, 0x11, 0x15, 0x12, 0x0D},
	'R': {0x1E, 0x11, 0x11, 0x1E, 0x14, 0x12, 0x11},
	'S': {0x0F, 0x10, 0x10, 0x0E, 0x01, 0x01, 0x1E},
	'T': {0x1F, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04},
	'U': {0x11, 0x11, 0x11, 0x11, 0x11, 0x11, 0x0E},
	'V': {0x11, 0x11, 0x11, 0x11, 0x11, 0x0A, 0x04},
	'W': {0x11, 0x11, 0x11, 0x15, 0x15, 0x1B, 0x11},
	'X': {0x11, 0x11, 0x0A, 0x04, 0x0A, 0x11, 0x11},
	'Y': {0x11, 0x11, 0x0A, 0x04, 0x04, 0x04, 0x04},
	'Z': {0x1F, 0x01, 0x02, 0x04, 0x08, 0x10, 0x1F},
}

func drawText(img *image.RGBA, x, y, sc int, text string, col color.RGBA) {
	up := strings.ToUpper(text)
	cx := x
	for i := 0; i < len(up); i++ {
		glyph, ok := font5x7[up[i]]
		if !ok {
			glyph = font5x7['-']
		}
		for row := 0; row < 7; row++ {
			bits := glyph[row]
			for bit := 0; bit < 5; bit++ {
				if (bits & (1 << (4 - bit))) != 0 {
					px := cx + bit*sc
					py := y + row*sc
					fillRect(img, px, py, px+sc, py+sc, col)
				}
			}
		}
		cx += 6 * sc
	}
}
