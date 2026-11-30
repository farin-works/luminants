package ratings

import "testing"

func TestCalculate(t *testing.T) {
	for _, v := range []struct{ w, l, aw, al int }{{1000, 1000, 1016, 984}, {2000, 2000, 2012, 1988}, {1200, 1000, 1208, 992}, {1000, 1200, 1024, 1176}, {100, 0, 100, 0}} {
		w, l := Calculate(v.w, v.l)
		if w != v.aw || l != v.al {
			t.Errorf("%d,%d: got %d,%d expected %d,%d", v.w, v.l, w, l, v.aw, v.al)
		}
	}
}
func TestTiers(t *testing.T) {
	for _, v := range []struct{ elo, level, cadet int }{{799, 0, 5}, {800, 0, 4}, {850, 0, 3}, {900, 0, 2}, {950, 0, 1}, {999, 0, 1}, {1000, 1, 0}, {1150, 2, 0}, {1300, 3, 0}, {1450, 4, 0}, {1600, 5, 0}, {1750, 6, 0}, {2000, 7, 0}} {
		r := Classify(v.elo, 10, 1001, 1000)
		if r.Level != v.level || r.Cadet != v.cadet || r.Luminant {
			t.Errorf("elo %d: %+v", v.elo, r)
		}
	}
	if !Classify(2000, 9, 1, 1000).Calibrating || !Classify(2000, 10, 1000, 1000).Luminant || Classify(1999, 10, 1, 1000).Luminant {
		t.Fatal("calibration or top boundary")
	}
}
