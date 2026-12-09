package paginator

import "testing"

func TestKeysetTieBreakingAndEndCursor(t *testing.T) {
	items := []Item{
		{ID: 30, Score: 90},
		{ID: 10, Score: 100},
		{ID: 20, Score: 90},
		{ID: 5, Score: 90},
		{ID: 40, Score: 70},
	}
	p1, s1, id1 := Paginate(items, nil, nil, 2)
	if len(p1) != 2 || p1[0].ID != 10 || p1[1].ID != 5 || s1 == nil || id1 == nil {
		t.Fatalf("unexpected page 1: %+v", p1)
	}
	p2, s2, id2 := Paginate(items, s1, id1, 2)
	if len(p2) != 2 || p2[0].ID != 20 || p2[1].ID != 30 || s2 == nil || id2 == nil {
		t.Fatalf("unexpected page 2: %+v", p2)
	}
	p3, s3, id3 := Paginate(items, s2, id2, 2)
	if len(p3) != 1 || p3[0].ID != 40 || s3 != nil || id3 != nil {
		t.Fatalf("expected nil cursor on terminal page, got %+v s3=%v id3=%v", p3, s3, id3)
	}
}
