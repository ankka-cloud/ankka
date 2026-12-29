package ankka

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/ankka-cloud/ankka-go/internal/pb"
	"google.golang.org/protobuf/proto"
)

// leavesSidecar answers the seven calls about a leave (1.25, and 1.26 for its changes), or refuses each with refuse.
type leavesSidecar struct {
	pb.UnimplementedClientServer
	refuse   *pb.Error
	standing *pb.LeaveStanding
	asked    []proto.Message
	sent     *pb.ServiceRequest
}

func (f *leavesSidecar) AskLeave(_ context.Context, r *pb.AskLeaveRequest) (*pb.AskLeaveReply, error) {
	f.asked = append(f.asked, r)
	if f.refuse != nil {
		return &pb.AskLeaveReply{Reply: &pb.AskLeaveReply_Error{Error: f.refuse}}, nil
	}
	address := "https://console.example/leaves"
	return &pb.AskLeaveReply{Reply: &pb.AskLeaveReply_Asked{Asked: &pb.LeaveAsked{Code: "WXYZ", Address: &address, OpenUntilMillis: 600_000}}}, nil
}

func (f *leavesSidecar) LeaveOutcome(_ context.Context, r *pb.LeaveOutcomeRequest) (*pb.LeaveOutcomeReply, error) {
	f.asked = append(f.asked, r)
	if f.refuse != nil {
		return &pb.LeaveOutcomeReply{Reply: &pb.LeaveOutcomeReply_Error{Error: f.refuse}}, nil
	}
	return &pb.LeaveOutcomeReply{Reply: &pb.LeaveOutcomeReply_Standing{Standing: f.standing}}, nil
}

func (f *leavesSidecar) LeaveToken(_ context.Context, r *pb.LeaveTokenRequest) (*pb.LeaveTokenReply, error) {
	f.asked = append(f.asked, r)
	if f.refuse != nil {
		return &pb.LeaveTokenReply{Reply: &pb.LeaveTokenReply_Error{Error: f.refuse}}, nil
	}
	return &pb.LeaveTokenReply{Reply: &pb.LeaveTokenReply_Token{Token: &pb.TokenUnderLeave{Token: "signed", ExpiresAtMillis: 300_000}}}, nil
}

func (f *leavesSidecar) EndLeave(_ context.Context, r *pb.EndLeaveRequest) (*pb.EndLeaveReply, error) {
	f.asked = append(f.asked, r)
	return &pb.EndLeaveReply{Error: f.refuse}, nil
}

func (f *leavesSidecar) LeaveReads(_ context.Context, r *pb.LeaveReadsRequest) (*pb.LeaveReadsReply, error) {
	f.asked = append(f.asked, r)
	return &pb.LeaveReadsReply{Error: f.refuse, Readings: []*pb.LeaveReading{{Reading: "GET /projects/shop", Answered: 3, Refused: 1}}}, nil
}

func (f *leavesSidecar) LeaveChanges(_ context.Context, r *pb.LeaveChangesRequest) (*pb.LeaveChangesReply, error) {
	f.asked = append(f.asked, r)
	return &pb.LeaveChangesReply{Error: f.refuse, Services: []*pb.ServiceChanges{{Project: "shop", Name: "orders", Answered: 2, Refused: 1}, {Project: "shop", Name: "stock"}}}, nil
}

func (f *leavesSidecar) ControlPlaneRead(_ context.Context, r *pb.ControlPlaneReadRequest) (*pb.ControlPlaneReadReply, error) {
	f.asked = append(f.asked, r)
	if f.refuse != nil {
		return &pb.ControlPlaneReadReply{Reply: &pb.ControlPlaneReadReply_Error{Error: f.refuse}}, nil
	}
	return &pb.ControlPlaneReadReply{Reply: &pb.ControlPlaneReadReply_Response{Response: &pb.HttpResponse{Status: 403, ContentType: "application/json", Body: []byte(`{}`)}}}, nil
}

func (f *leavesSidecar) Request(_ context.Context, r *pb.ServiceRequest) (*pb.ServiceReply, error) {
	f.sent = r
	return &pb.ServiceReply{Result: &pb.ServiceReply_Response{Response: &pb.HttpResponse{Status: 200, Body: []byte("theirs")}}}, nil
}

func startLeaves(t *testing.T, f pb.ClientServer) context.Context {
	return withMetadata(startFakeServer(t, f), Metadata{"traceparent": "00-abc-def-01"})
}

// everyLeaveCall is each call about a leave, for what is true of them all.
var everyLeaveCall = map[string]func(context.Context) error{
	"AskLeave":         func(ctx context.Context) error { _, err := AskLeave(ctx, LeaveTerms{Reference: "m"}); return err },
	"LeaveOutcome":     func(ctx context.Context) error { _, err := LeaveOutcome(ctx, "WXYZ"); return err },
	"LeaveToken":       func(ctx context.Context) error { _, err := LeaveToken(ctx, "l1"); return err },
	"EndLeave":         func(ctx context.Context) error { return EndLeave(ctx, "l1") },
	"LeaveReads":       func(ctx context.Context) error { _, err := LeaveReads(ctx, "l1"); return err },
	"LeaveChanges":     func(ctx context.Context) error { _, err := LeaveChanges(ctx, "l1"); return err },
	"ReadControlPlane": func(ctx context.Context) error { _, err := ReadControlPlane(ctx, "l1", "/projects"); return err },
	"CallServiceUnder": func(ctx context.Context) error {
		_, err := CallServiceUnder(ctx, "l1", "orders", ServiceRequest{Method: "GET", Path: "/"})
		return err
	},
}

func TestALeaveIsAskedForOnItsTerms(t *testing.T) {
	f := &leavesSidecar{}
	ctx := startLeaves(t, f)
	got, err := AskLeave(ctx, LeaveTerms{Reference: "meeting-42", Organizations: []string{"acme"}, Lasts: time.Hour})
	if err != nil || got.Code != "WXYZ" || got.Address != "https://console.example/leaves" || !got.OpenUntil.Equal(time.UnixMilli(600_000)) {
		t.Fatalf("got %+v, %v", got, err)
	}
	asked := f.asked[0].(*pb.AskLeaveRequest)
	if asked.GetAllows() != "read" || asked.GetReference() != "meeting-42" || asked.GetLastsSeconds() != 3600 || !reflect.DeepEqual(asked.GetOrganizations(), []string{"acme"}) {
		t.Fatalf("asked %v", asked)
	}
	if _, err := AskLeave(ctx, LeaveTerms{Reference: "meeting-42"}); err != nil {
		t.Fatal(err)
	}
	if asked := f.asked[1].(*pb.AskLeaveRequest); asked.LastsSeconds != nil || len(asked.GetOrganizations()) != 0 {
		t.Fatalf("terms left out were sent: %v", asked)
	}
	// An empty list would read on the wire as every organization.
	_, err = AskLeave(ctx, LeaveTerms{Reference: "meeting-42", Organizations: []string{}})
	var refused *LeaveRefusedError
	if !errors.As(err, &refused) || len(f.asked) != 2 {
		t.Fatalf("no organization at all was asked for: %v", err)
	}
}

func TestEachOutcomeOfALeaveIsRead(t *testing.T) {
	leave, bound := "l1", int64(900_000)
	display := "Ada"
	for state, want := range map[pb.LeaveState]LeaveStanding{
		pb.LeaveState_LEAVE_OPEN:     {State: LeaveOpen},
		pb.LeaveState_LEAVE_DECLINED: {State: LeaveDeclined},
		pb.LeaveState_LEAVE_LAPSED:   {State: LeaveLapsed},
		pb.LeaveState_LEAVE_GIVEN:    {State: LeaveGiven, Leave: "l1", Person: LeavePerson{Subject: "ada", Display: "Ada"}, Bound: time.UnixMilli(bound).UTC(), Allows: LeaveAllowsRead},
	} {
		f := &leavesSidecar{standing: &pb.LeaveStanding{State: state}}
		if state == pb.LeaveState_LEAVE_GIVEN {
			f.standing.Leave, f.standing.BoundMillis = &leave, &bound
			f.standing.Person = &pb.LeavePerson{Subject: "ada", Display: &display}
		}
		if got, err := LeaveOutcome(startLeaves(t, f), "WXYZ"); err != nil || !reflect.DeepEqual(got, want) {
			t.Fatalf("%v: got %+v, %v", state, got, err)
		}
	}
	if _, err := LeaveOutcome(startLeaves(t, &leavesSidecar{standing: &pb.LeaveStanding{}}), "WXYZ"); err == nil {
		t.Fatal("a state this SDK does not know was read")
	}
}

func TestATokenTheReadsAndTheControlPlaneAreRead(t *testing.T) {
	ctx := startLeaves(t, &leavesSidecar{})
	if got, err := LeaveToken(ctx, "l1"); err != nil || got != (TokenUnderLeave{Value: "signed", ExpiresAt: time.UnixMilli(300_000).UTC()}) {
		t.Fatalf("got %+v, %v", got, err)
	}
	if got, err := LeaveReads(ctx, "l1"); err != nil || !reflect.DeepEqual(got, []LeaveReading{{Reading: "GET /projects/shop", Answered: 3, Refused: 1}}) {
		t.Fatalf("got %+v, %v", got, err)
	}
	// Whatever the control plane answers is an answer.
	if got, err := ReadControlPlane(ctx, "l1", "/projects/shop"); err != nil || got.Status != 403 || string(got.Body) != "{}" {
		t.Fatalf("got %+v, %v", got, err)
	}
	if err := EndLeave(ctx, "l1"); err != nil {
		t.Fatal(err)
	}
}

func TestACallUnderALeaveCarriesItsTokenAndNoOther(t *testing.T) {
	f := &leavesSidecar{}
	given := http.Header{"authorization": {"Basic mine"}, "Authorization": {"Bearer mine"}, "X-Trace": {"t"}}
	got, err := CallServiceUnder(startLeaves(t, f), "l1", "orders", ServiceRequest{Project: "shop", Method: "GET", Path: "/orders", Headers: given})
	if err != nil || string(got.Body) != "theirs" {
		t.Fatalf("got %+v, %v", got, err)
	}
	sent := map[string][]string{}
	for _, h := range f.sent.GetHeaders() {
		sent[h.GetName()] = append(sent[h.GetName()], h.GetValue())
	}
	if !reflect.DeepEqual(sent, map[string][]string{"Authorization": {"Bearer signed"}, "X-Trace": {"t"}}) {
		t.Fatalf("sent %v", sent)
	}
	if f.sent.GetProject() != "shop" || f.sent.GetService() != "orders" || len(given) != 3 {
		t.Fatalf("sent %v, given %v", f.sent, given)
	}
}

func TestEveryCallAboutALeaveCarriesTheHandlersMetadata(t *testing.T) {
	for name, call := range everyLeaveCall {
		f := &leavesSidecar{standing: &pb.LeaveStanding{State: pb.LeaveState_LEAVE_OPEN}}
		if err := call(startLeaves(t, f)); err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		md := metadataFromPb(f.asked[0].(interface{ GetMetadata() *pb.Metadata }).GetMetadata())
		if md["traceparent"] != "00-abc-def-01" {
			t.Errorf("%s carried %v", name, md)
		}
	}
}

func TestARefusedLeaveAnUnavailableOneAndAnOlderRuntimeAreTold(t *testing.T) {
	for name, call := range everyLeaveCall {
		f := &leavesSidecar{refuse: &pb.Error{Code: pb.ErrorCode_CONFLICT, Message: "the leave was ended by the person"}}
		err := call(startLeaves(t, f))
		var refused *LeaveRefusedError
		if !errors.As(err, &refused) || refused.Code != Conflict || err.Error() != "the leave was ended by the person" {
			t.Errorf("%s refused: %v", name, err)
		}
		if f.sent != nil {
			t.Errorf("%s sent a request under a refused leave", name)
		}
		f = &leavesSidecar{refuse: &pb.Error{Code: pb.ErrorCode_UNAVAILABLE, Message: "the control plane did not answer"}}
		err = call(startLeaves(t, f))
		var unavailable *LeavesUnavailableError
		if !errors.As(err, &unavailable) || errors.As(err, &refused) {
			t.Errorf("%s unavailable: %v", name, err)
		}
		f = &leavesSidecar{refuse: &pb.Error{Code: pb.ErrorCode_INTERNAL, Message: "the runtime broke"}}
		err = call(startLeaves(t, f))
		if fault, ok := AsRefusal(err); !ok || fault.Code != Internal || errors.As(err, &refused) {
			t.Errorf("%s of a runtime that failed: %v", name, err)
		}
		err = call(startLeaves(t, &pb.UnimplementedClientServer{}))
		var old *ProtocolTooOldError
		needs := "1.25"
		if name == "LeaveChanges" {
			needs = "1.26"
		}
		if !errors.As(err, &old) || old.Needs != needs || !strings.Contains(err.Error(), needs) {
			t.Errorf("%s of a runtime without it: %v", name, err)
		}
	}
}

func TestAPrintedTokenShowsNoCredential(t *testing.T) {
	token := TokenUnderLeave{Value: "signed", ExpiresAt: time.UnixMilli(300_000).UTC()}
	for _, verb := range []string{"%v", "%+v", "%#v", "%s"} {
		if printed := fmt.Sprintf(verb, token) + fmt.Sprintf(verb, &token); strings.Contains(printed, "signed") {
			t.Errorf("%s prints the token: %s", verb, printed)
		}
	}
}

func TestTheActingServiceReachesARouteASocketAndATool(t *testing.T) {
	in := &pb.Principal{Subject: "ada", Acting: &pb.Acting{Project: "meetings", Service: "smith", Leave: "l1", Reference: "meeting-42", Allows: "read"}}
	want := Acting{Project: "meetings", Service: "smith", Leave: "l1", Reference: "meeting-42", Allows: "read"}
	// Routes, streams and sockets are all handed requestOf's request.
	req := requestOf(newRoute("GET", "/"), &pb.HttpRequest{Principal: in})
	if req.Principal.Acting == nil || !reflect.DeepEqual(*req.Principal.Acting, want) || !req.Principal.Acting.ReadOnly() {
		t.Fatalf("a route's principal: %+v", req.Principal)
	}
	req = requestOf(newRoute("GET", "/"), &pb.HttpRequest{Principal: &pb.Principal{Subject: "ada"}})
	if req.Principal.Acting != nil || req.Principal.Acting.ReadOnly() {
		t.Fatalf("a person's own principal: %+v", req.Principal)
	}
	var told *Principal
	tool := NewMcpEndpoint("/mcp", AllowClientKeys(), McpTool("who", "Who asks", func(ctx context.Context, _ struct{}) (string, error) {
		told = RequestFrom(ctx).Principal
		return "", nil
	}))
	svc := NewService(tool)
	if _, err := svc.decls.mcpTools["/mcp"](context.Background(), &pb.McpToolRequest{EndpointId: "/mcp", Tool: "who", Principal: in}); err != nil {
		t.Fatal(err)
	}
	if told == nil || told.Acting == nil || !reflect.DeepEqual(*told.Acting, want) {
		t.Fatalf("a tool's principal: %+v", told)
	}
}

func TestTheMarksAreDeclaredAndARoutesOwnReplacesTheEndpoints(t *testing.T) {
	ok := func(context.Context, *Request) (string, error) { return "", nil }
	svc := NewService(NewEndpoint("/orders", AllowAll(), EndpointOnlyReads(), EndpointRefusesActing(),
		Get("/unsaid", ok), Get("/marked", ok).OnlyReads().RefusesActing(), Get("/not", ok).OnlyReads(false).RefusesActing(false)))
	e := svc.Spec().GetEndpoints()[0]
	if !e.GetOnlyReads() || !e.GetRefusesActing() {
		t.Fatalf("the endpoint: %v", e)
	}
	yes, no := true, false
	for i, want := range []*bool{nil, &yes, &no} {
		r := e.GetRoutes()[i]
		if !reflect.DeepEqual(r.OnlyReads, want) || !reflect.DeepEqual(r.RefusesActing, want) {
			t.Errorf("%s: %v", r.GetId(), r)
		}
	}
}

func TestARuntimeAt124RefusesTheMarks(t *testing.T) {
	ok := func(context.Context, *Request) (string, error) { return "", nil }
	for name, e := range map[string]*Endpoint{
		"route only reads":         NewEndpoint("/orders", AllowAll(), Get("/", ok).OnlyReads()),
		"route refuses acting":     NewEndpoint("/orders", AllowAll(), Get("/", ok).RefusesActing()),
		"endpoint only reads":      NewEndpoint("/orders", AllowAll(), EndpointOnlyReads(), Get("/", ok)),
		"endpoint refuses acting":  NewEndpoint("/orders", AllowAll(), EndpointRefusesActing(), Get("/", ok)),
		"route in marked endpoint": NewEndpoint("/orders", AllowAll(), Get("/", ok).OnlyReads(false)),
	} {
		d := NewService(e).decls
		if why := d.refusal("1.24"); !strings.Contains(why, "speaks protocol 1.24") || !strings.Contains(why, "needs 1.25") || !strings.Contains(why, "/orders") {
			t.Errorf("%s at 1.24: %q", name, why)
		}
		if why := d.refusal("1.25"); why != "" {
			t.Errorf("%s at 1.25: %q", name, why)
		}
	}
	if why := NewService(NewEndpoint("/orders", AllowAll(), Get("/", ok))).decls.refusal("1.24"); why != "" {
		t.Errorf("an endpoint with neither mark: %q", why)
	}
}

func TestALeaveThatAllowsChangesIsAskedForAtTheServicesItNames(t *testing.T) {
	f := &leavesSidecar{}
	ctx := startLeaves(t, f)
	at := []ServiceRef{{Project: "shop", Name: "orders"}, {Project: "warehouse", Name: "stock"}}
	if _, err := AskLeave(ctx, LeaveTerms{ChangesAt: at, Reference: "meeting-42", Lasts: time.Minute}); err != nil {
		t.Fatal(err)
	}
	asked := f.asked[0].(*pb.AskLeaveRequest)
	if asked.GetAllows() != "change" || !reflect.DeepEqual(serviceRefsFromPb(asked.GetServices()), at) || asked.GetLastsSeconds() != 60 || asked.GetReference() != "meeting-42" {
		t.Fatalf("asked %v", asked)
	}
	// A list that came out empty is not a read-only leave: the control plane refuses it in its words.
	if _, err := AskLeave(ctx, LeaveTerms{ChangesAt: []ServiceRef{}, Reference: "meeting-42"}); err != nil {
		t.Fatal(err)
	}
	if asked := f.asked[1].(*pb.AskLeaveRequest); asked.GetAllows() != "change" || len(asked.GetServices()) != 0 {
		t.Fatalf("asked %v", asked)
	}
	if _, err := AskLeave(ctx, LeaveTerms{Reference: "meeting-42"}); err != nil {
		t.Fatal(err)
	}
	if asked := f.asked[2].(*pb.AskLeaveRequest); asked.GetAllows() != "read" || len(asked.GetServices()) != 0 {
		t.Fatalf("a read-only leave was asked for as %v", asked)
	}
}

func TestALeaveThatAllowsChangesIsNotAskedOfAnOlderRuntime(t *testing.T) {
	at := []ServiceRef{{Project: "shop", Name: "orders"}}
	for name, terms := range map[string]LeaveTerms{
		"ChangesAt":            {ChangesAt: at, Reference: "m"},
		"Allows alone":         {Allows: LeaveAllowsChange, Reference: "m"},
		"services under read":  {Allows: LeaveAllowsRead, ChangesAt: at, Reference: "m"},
		"ChangesAt, but empty": {ChangesAt: []ServiceRef{}, Reference: "m"},
	} {
		f := &leavesSidecar{}
		ctx := startLeaves(t, f)
		svc := NewService()
		ClientFrom(ctx).decls = svc.decls
		if _, err := svc.discover(ctx, &pb.SidecarInfo{ProtocolVersion: "1.25"}); err != nil {
			t.Fatal(err)
		}
		_, err := AskLeave(ctx, terms)
		var old *ProtocolTooOldError
		if !errors.As(err, &old) || old.Needs != "1.26" || !strings.Contains(err.Error(), "1.25") || len(f.asked) != 0 {
			t.Errorf("%s of a 1.25 runtime: %v, asked %v", name, err, f.asked)
		}
		// A read-only leave is asked of it as before, and one that allows changes once it is replaced.
		if _, err := AskLeave(ctx, LeaveTerms{Reference: "m"}); err != nil {
			t.Errorf("a read-only leave of a 1.25 runtime: %v", err)
		}
		if _, err := svc.discover(ctx, &pb.SidecarInfo{ProtocolVersion: "1.26"}); err != nil {
			t.Fatal(err)
		}
		if _, err := AskLeave(ctx, terms); err != nil {
			t.Errorf("%s of a 1.26 runtime: %v", name, err)
		}
	}
}

func TestAGivenLeaveSaysWhatItAllowsAndWhere(t *testing.T) {
	leave := "l1"
	f := &leavesSidecar{standing: &pb.LeaveStanding{State: pb.LeaveState_LEAVE_GIVEN, Leave: &leave, Allows: "change",
		Services: []*pb.ServiceRef{{Project: "shop", Name: "orders"}}}}
	got, err := LeaveOutcome(startLeaves(t, f), "WXYZ")
	if err != nil || got.Allows != LeaveAllowsChange || !reflect.DeepEqual(got.Services, []ServiceRef{{Project: "shop", Name: "orders"}}) {
		t.Fatalf("got %+v, %v", got, err)
	}
}

func TestTheChangesUnderALeaveAreCountedByService(t *testing.T) {
	got, err := LeaveChanges(startLeaves(t, &leavesSidecar{}), "l1")
	want := []ServiceChanges{{Service: ServiceRef{Project: "shop", Name: "orders"}, Answered: 2, Refused: 1}, {Service: ServiceRef{Project: "shop", Name: "stock"}}}
	if err != nil || !reflect.DeepEqual(got, want) || got[0].Service.String() != "shop/orders" {
		t.Fatalf("got %+v, %v", got, err)
	}
}

func TestAnActingServiceSaysWhetherItMayChangeAndWhere(t *testing.T) {
	in := &pb.Principal{Subject: "ada", Acting: &pb.Acting{Allows: "change", Services: []*pb.ServiceRef{{Project: "shop", Name: "orders"}}}}
	acting := requestOf(newRoute("POST", "/"), &pb.HttpRequest{Principal: in}).Principal.Acting
	if !acting.AllowsChanges() || acting.ReadOnly() || !reflect.DeepEqual(acting.Services, []ServiceRef{{Project: "shop", Name: "orders"}}) {
		t.Fatalf("under a leave that allows changes: %+v", acting)
	}
	in.Acting = &pb.Acting{Allows: "read"}
	if acting := requestOf(newRoute("POST", "/"), &pb.HttpRequest{Principal: in}).Principal.Acting; acting.AllowsChanges() || len(acting.Services) != 0 {
		t.Fatalf("under a read-only leave: %+v", acting)
	}
	var nobody *Acting
	if nobody.AllowsChanges() {
		t.Fatal("a person's own request reads as a service's")
	}
}

func TestTheChangingMarkIsDeclaredAndARoutesOwnReplacesTheEndpoints(t *testing.T) {
	ok := func(context.Context, *Request) (string, error) { return "", nil }
	svc := NewService(NewEndpoint("/orders", AllowAll(), EndpointChangesForPerson(),
		Get("/unsaid", ok), Get("/marked", ok).ChangesForPerson(), Get("/not", ok).ChangesForPerson(false).OnlyReads()))
	if p := svc.Problems(); len(p) != 0 {
		t.Fatalf("problems: %v", p)
	}
	e := svc.Spec().GetEndpoints()[0]
	if !e.GetChangesForPerson() {
		t.Fatalf("the endpoint: %v", e)
	}
	yes, no := true, false
	for i, want := range []*bool{nil, &yes, &no} {
		if r := e.GetRoutes()[i]; !reflect.DeepEqual(r.ChangesForPerson, want) {
			t.Errorf("%s: %v", r.GetId(), r)
		}
	}
	if e := NewService(NewEndpoint("/orders", AllowAll(), Get("/", ok))).Spec().GetEndpoints()[0]; e.GetChangesForPerson() || e.GetRoutes()[0].ChangesForPerson != nil {
		t.Errorf("an endpoint with no mark: %v", e)
	}
}

func TestMarksThatContradictEachOtherAreRefusedAtStart(t *testing.T) {
	ok := func(context.Context, *Request) (string, error) { return "", nil }
	socket := func(context.Context, *Socket) error { return nil }
	const (
		reads   = "GET /orders/x is marked as only reading and as changing for a person; it can be one or the other"
		refuses = "GET /orders/x is marked as changing for a person and refuses acting services; it can be one or the other"
		opens   = "GET /orders/x opens a socket, which no leave opens; it cannot be marked as changing for a person"
	)
	for name, c := range map[string]struct {
		endpoint *Endpoint
		want     []string
	}{
		"reads, on the route":                {NewEndpoint("/orders", AllowAll(), Get("/x", ok).ChangesForPerson().OnlyReads()), []string{reads}},
		"refuses, on the route":              {NewEndpoint("/orders", AllowAll(), Get("/x", ok).ChangesForPerson().RefusesActing()), []string{refuses}},
		"both, on the route":                 {NewEndpoint("/orders", AllowAll(), Get("/x", ok).ChangesForPerson().RefusesActing().OnlyReads()), []string{reads, refuses}},
		"reads, on the endpoint":             {NewEndpoint("/orders", AllowAll(), EndpointOnlyReads(), Get("/x", ok).ChangesForPerson()), []string{reads}},
		"changes, on the endpoint":           {NewEndpoint("/orders", AllowAll(), EndpointChangesForPerson(), Get("/x", ok).RefusesActing()), []string{refuses}},
		"the route's own replaces it":        {NewEndpoint("/orders", AllowAll(), EndpointOnlyReads(), Get("/x", ok).ChangesForPerson().OnlyReads(false)), nil},
		"a socket's own mark":                {NewEndpoint("/orders", AllowAll(), SocketRoute("/x", socket).ChangesForPerson()), []string{opens}},
		"a socket in a marked endpoint":      {NewEndpoint("/orders", AllowAll(), EndpointChangesForPerson(), SocketRoute("/x", socket)), nil},
		"only reads and refuses, as in 1.25": {NewEndpoint("/orders", AllowAll(), Get("/x", ok).OnlyReads().RefusesActing()), nil},
	} {
		var got []string
		for _, p := range NewService(c.endpoint).Problems() {
			got = append(got, p.Message)
		}
		if !reflect.DeepEqual(got, c.want) {
			t.Errorf("%s: %q", name, got)
		}
	}
}

func TestARuntimeAt125RefusesTheChangingMark(t *testing.T) {
	ok := func(context.Context, *Request) (string, error) { return "", nil }
	for name, e := range map[string]*Endpoint{
		"route":                    NewEndpoint("/orders", AllowAll(), Get("/", ok).ChangesForPerson()),
		"endpoint":                 NewEndpoint("/orders", AllowAll(), EndpointChangesForPerson(), Get("/", ok)),
		"route in marked endpoint": NewEndpoint("/orders", AllowAll(), Get("/", ok).ChangesForPerson(false)),
	} {
		d := NewService(e).decls
		if why := d.refusal("1.25"); !strings.Contains(why, "speaks protocol 1.25") || !strings.Contains(why, "needs 1.26") || !strings.Contains(why, "/orders") {
			t.Errorf("%s at 1.25: %q", name, why)
		}
		if why := d.refusal("1.26"); why != "" {
			t.Errorf("%s at 1.26: %q", name, why)
		}
	}
}
