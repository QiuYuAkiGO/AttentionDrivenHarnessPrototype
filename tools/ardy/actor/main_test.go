package main

import (
	"bytes"
	"math"
	"testing"
)

func TestLocalFrameAtSpawn(t *testing.T) {
	input := frame{
		Root: vec3{0, 0, -500}, Yaw: -math.Pi / 2,
		Trackers:  [][]float64{{0, 1600, 0}, {-240, 1000, -200}, {300.5, 1700, -250}},
		Rotations: [][]float64{{0, 0, 0, 1}, {0, 0, 0, 1}, {.5, .5, .5, .5}},
	}
	p, err := input.poseAt(actorState{Root: vec3{1000, 80, 200}, Yaw: 16384}, 3)
	if err != nil || p.Root != (vec3{500, 80, 200}) || p.Yaw != 0 || p.Flags != 1 ||
		p.Trackers[2] != ([3]int16{601, 3400, -500}) || p.Rotation[2][3] != .5 {
		t.Fatalf("bad projection: %+v %v", p, err)
	}
	input.Trackers[2][0] = 32768
	if _, err := input.poseAt(actorState{}, 4); err == nil {
		t.Fatal("accepted tracker overflow")
	}
}

func TestEchoMatchesBodyEvenWhenRootCorrected(t *testing.T) {
	room := roomState{SelfID: 1, SelfGen: 2, Actors: map[uint16]actorState{1: {Gen: 2, Online: true}}, Sequences: map[uint16]sequenceState{}}
	p := pose{Flags: 1, Seq: 1}
	for j := range p.Rotation {
		p.Rotation[j][3] = 1
	}
	sent := map[uint16]pose{1: p, 2: p}
	p.ActorID = 1
	p.Gen = 2
	p.Root[0] = 30
	p.Rotation[1][3] = -1
	var replay bytes.Buffer
	r := report{echo: &replay}
	if err := r.check(&room, p, sent, 2); err != nil || r.Matched != 1 || r.Final || r.Corrections != 1 {
		t.Fatalf("echo %v %v", r, err)
	}
	p.Seq, p.Tick = 2, 2
	p.Trackers[2][1] = 1200
	if r.check(&room, p, sent, 2) == nil || r.Final {
		t.Fatal("wrong tracker confirmed")
	}
	got, err := decodePose(replay.Bytes())
	if err != nil || got.Seq != 1 || got.Root[0] != 30 || got.ActorID != room.SelfID {
		t.Fatalf("expected only the verified echo with corrected root, got %v %v", got, err)
	}
}
