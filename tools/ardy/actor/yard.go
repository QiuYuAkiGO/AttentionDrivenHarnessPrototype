package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"math"
	"os"
	"time"

	"github.com/gorilla/websocket"
)

// Opt in to aimed commands only for this local experiment. Reuse the stock
// authentication and transport unchanged. Do not retain the asset token.
type yardJoin struct{ sessionWire }

func (w yardJoin) WriteMessage(kind int, data []byte) error {
	var header struct{ Type string }
	if kind == websocket.TextMessage && json.Unmarshal(data, &header) == nil && header.Type == "room.join" {
		data = []byte(`{"type":"room.join","room":"lobby","world_stream":1,"prop_aim":1}`)
	}
	return w.sessionWire.WriteMessage(kind, data)
}
func (w yardJoin) ReadMessage() (int, []byte, error) {
	kind, data, err := w.sessionWire.ReadMessage()
	var header struct {
		Type string
		Aim  int `json:"prop_aim"`
	}
	if err == nil && json.Unmarshal(data, &header) == nil && header.Type == "world.snapshot" && header.Aim != 1 {
		return 0, nil, errors.New("server did not confirm aimed interaction")
	}
	return kind, data, err
}

type yardRequest struct {
	Frames            []frame
	Op, Prop, Support string
	Hand              int
}
type handAim struct {
	Source string `json:"source"`
	Origin vec3   `json:"origin"`
	Hit    vec3   `json:"hit"`
}

// Contact comes from the echoed controller, after server root correction.
// VRlite's free cube anchor is its bottom centre, in millimetres.
func contact(p pose, hand int, op string, box propState, support int32) handAim {
	s, c := math.Sincos(float64(p.Yaw) * 2 * math.Pi / 65536)
	t := p.Trackers[hand]
	x, z := float64(t[0])/2, float64(t[2])/2
	grip := vec3{p.Root[0] + int32(math.Round(c*x+s*z)), p.Root[1] + int32(math.Round(float64(t[1])/2)), p.Root[2] + int32(math.Round(-s*x+c*z))}
	hit := grip
	if op == "grab" {
		for k, offset := range (vec3{350, 0, 350}) {
			lo := box.Position[k] - offset
			hit[k] = min(lo+700, max(lo, grip[k]))
		}
	} else {
		hit[1] = support
	}
	return handAim{"vr_hand", grip, hit}
}

func yardSession(dir, echo string) error {
	if dir == "" || echo == "" {
		return errors.New("profile and echo file required")
	}
	input := bufio.NewScanner(os.Stdin)
	input.Buffer(make([]byte, 4096), 256*1024)
	var hello struct {
		Invite      string
		RequireEcho bool `json:"require_echo"`
	}
	if !input.Scan() || json.Unmarshal(input.Bytes(), &hello) != nil {
		return errors.New("invite required")
	}
	inv, err := parseInvite(hello.Invite)
	if err != nil || inv.Host != "127.0.0.1" {
		return errors.New("expected loopback")
	}
	lease, err := lockProfile(dir)
	if err != nil {
		return err
	}
	defer lease.Close()
	id, err := loadIdentity(dir)
	if err != nil {
		return err
	}
	if err = id.checkBinding(inv); err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Minute)
	defer cancel()
	mode := "auto"
	if hello.RequireEcho {
		// An audited turn cannot recover dropped datagrams by inventing poses.
		mode = "wss"
	}
	conn, _, link, err := connect(ctx, inv, mode)
	if err != nil {
		return err
	}
	defer conn.Close()
	if err = id.saveBinding(inv); err != nil {
		return err
	}
	initial, err := authenticate(yardJoin{conn}, inv, id, actorName)
	if err != nil {
		return err
	}
	var room roomState
	if _, err = room.apply(initial, actorName); err != nil {
		return err
	}
	file, err := os.OpenFile(echo, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	defer file.Close()
	inputs := make(chan yardRequest)
	go func() {
		defer close(inputs)
		for input.Scan() {
			var req yardRequest
			dec := json.NewDecoder(bytes.NewReader(input.Bytes()))
			dec.DisallowUnknownFields()
			if dec.Decode(&req) != nil || dec.Decode(new(any)) != io.EOF {
				return
			}
			select {
			case inputs <- req:
			case <-ctx.Done():
				return
			}
		}
	}()
	events := receive(ctx, conn)
	beat := time.NewTicker(time.Second)
	defer beat.Stop()
	start := time.Now()
	lastPong := start
	var seq, rid int
	var aim *handAim
	var r report
	var req yardRequest
	var pending, ack, leaving bool
	var deadline time.Time
	var spawn actorState
	var sent map[uint16]pose
	var next int
	var clock <-chan time.Time
	var ticker *time.Ticker
	defer func() {
		if ticker != nil {
			ticker.Stop()
		}
	}()
	out := json.NewEncoder(os.Stdout)
	emit := func(status string) error {
		pending, ack = false, false
		deadline = time.Time{}
		return out.Encode(map[string]any{"status": status, "transport": link.protocol, "elapsed_ms": time.Since(start).Milliseconds(),
			"version": room.Version, "self": room.Actors[room.SelfID], "props": room.Props, "seq": seq,
			"sent": r.Sent, "matched": r.Matched, "root_corrections": r.Corrections, "rid": rid, "aim": aim})
	}
	if err = emit("joined"); err != nil {
		return err
	}
	for {
		var ready <-chan yardRequest
		if !pending && !leaving {
			ready = inputs
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-beat.C:
			if !deadline.IsZero() && time.Now().After(deadline) {
				return errors.New("no action confirmation")
			}
			if time.Since(lastPong) > 4*time.Second {
				return errors.New("lost heartbeat")
			}
			if !leaving {
				if err = sendJSON(conn, map[string]any{"type": "ping", "ts": time.Since(start).Milliseconds()}); err != nil {
					return err
				}
			}
		case cmd, ok := <-ready:
			if !ok || cmd.Op == "leave" {
				leaving = true
				deadline = time.Now().Add(3 * time.Second)
				if err = sendJSON(conn, map[string]any{"type": "room.leave"}); err != nil {
					return err
				}
				continue
			}
			if cmd.Op != "move" && cmd.Op != "grab" && cmd.Op != "release" {
				return errors.New("invalid op")
			}
			if cmd.Op != "move" {
				box, exists := room.Props[cmd.Prop]
				if !exists || cmd.Hand < 1 || cmd.Hand > 2 ||
					(cmd.Op == "grab" && box.Owner != 0) || (cmd.Op == "release" && box.Owner != room.SelfID) {
					return errors.New("invalid hand or ownership")
				}
				if cmd.Support != "" {
					s, found := room.Props[cmd.Support]
					if !found || s.Owner != 0 || cmd.Op != "release" {
						return errors.New("invalid support")
					}
				}
			}
			if len(cmd.Frames) < 30 || len(cmd.Frames) > 180 || seq+len(cmd.Frames) > 12000 {
				return errors.New("invalid clip size")
			}
			spawn = room.Actors[room.SelfID]
			for _, f := range cmd.Frames {
				if _, err = f.poseAt(spawn, 1); err != nil {
					return err
				}
			}
			req = cmd
			r = report{echo: file}
			sent = make(map[uint16]pose)
			aim = nil
			pending = true
			next = 0
			deadline = time.Now().Add(10 * time.Second)
			if hello.RequireEcho {
				deadline = time.Now().Add(time.Duration(len(req.Frames))*100*time.Millisecond + 3*time.Second)
			}
			ticker = time.NewTicker((time.Second + 29) / 30)
			clock = ticker.C
		case <-clock:
			seq++
			p, e := req.Frames[next].poseAt(spawn, uint16(seq))
			if e != nil {
				return e
			}
			data, e := encodePose(p)
			if e != nil {
				return e
			}
			if err = conn.SetWriteDeadline(time.Now().Add(writeTimeout)); err != nil {
				return err
			}
			if err = conn.WriteMessage(websocket.BinaryMessage, data); err != nil {
				return err
			}
			sent[p.Seq] = p
			r.Sent++
			next++
			// The room can coalesce consecutive poses, even over a reliable
			// stream. For audited runs keep only one unacknowledged pose.
			if hello.RequireEcho {
				clock = nil
			}
			if next == len(req.Frames) {
				ticker.Stop()
				clock = nil
			}
		case ev, ok := <-events:
			if ev.Err != nil || !ok {
				if leaving && ok && normalLeave(ev.Err) {
					r = report{}
					aim = nil
					return emit("left")
				}
				return errors.New("session connection closed")
			}
			if leaving {
				continue
			}
			if c := ev.Control; c != nil {
				switch c.Type {
				case "pong":
					lastPong = time.Now()
				case "world.state_patch":
					if _, err = room.apply(*c, actorName); err != nil {
						return err
					}
				case "command.ok":
					if !pending || aim == nil || c.RID != uint64(rid) {
						return errors.New("unmatched command ack")
					}
					ack = true
				case "error":
					if c.Scope == "pose" && c.Code == "rate_limited" {
						continue
					}
					if !pending || aim == nil || c.RID != uint64(rid) {
						return errors.New("server refused request")
					}
					if err = emit(c.Code); err != nil {
						return err
					}
				}
				if ack {
					box := room.Props[req.Prop]
					if (req.Op == "grab" && box.Owner == room.SelfID) || (req.Op == "release" && box.Owner == 0 && box.Position == aim.Hit) {
						if err = emit("confirmed"); err != nil {
							return err
						}
					}
				}
			}
			if ev.Pose != nil {
				ev.Datagram = []pose{*ev.Pose}
			}
			for _, p := range ev.Datagram {
				if !pending || aim != nil || p.ActorID != room.SelfID {
					continue
				}
				if err = r.check(&room, p, sent, seq); err != nil {
					return err
				}
				if hello.RequireEcho && int(p.Seq) == seq && r.Matched == next && next < len(req.Frames) {
					clock = ticker.C
				}
				if !r.Final || next != len(req.Frames) {
					continue
				}
				if req.Op == "move" {
					if err = emit("moved"); err != nil {
						return err
					}
					continue
				}
				var top int32
				if req.Support != "" {
					top = room.Props[req.Support].Position[1] + 700
				}
				a := contact(p, req.Hand, req.Op, room.Props[req.Prop], top)
				aim = &a
				rid++
				if err = sendJSON(conn, map[string]any{"type": "prop." + req.Op, "rid": rid, "prop": req.Prop, "aim": aim}); err != nil {
					return err
				}
				deadline = time.Now().Add(3 * time.Second)
			}
		}
	}
}
