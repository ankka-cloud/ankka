package testkit_test

import (
	"context"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	ankka "github.com/ankka-cloud/ankka-go"
	"github.com/ankka-cloud/ankka-go/testkit"
)

func whoAsks(_ context.Context, req *ankka.Request) (string, error) {
	p := req.Principal
	if a := p.Acting; a != nil {
		return fmt.Sprintf("%s by %s/%s %s %s %s", p.Subject, a.Project, a.Service, a.Leave, a.Reference, a.Allows), nil
	}
	return fmt.Sprintf("%s %s %v %s", p.Subject, p.Name, p.Roles, p.Claim("tier")), nil
}

// changing marks one route as changing for a person, and leaves the other unmarked.
var changing = ankka.NewEndpoint("/changing", ankka.Authenticate(ankka.Issuer("staff")),
	ankka.Get("/", whoAsks),
	ankka.Post("/marked", func(_ context.Context, req *ankka.Request, _ ankka.Unit) (string, error) {
		if req.Query.Get("taken") != "" {
			return "", &ankka.HttpProblem{Status: http.StatusConflict, Message: "it is taken"}
		}
		if a := req.Principal.Acting; a.AllowsChanges() {
			return fmt.Sprint("changed at ", a.Services), nil
		}
		return "changed", nil
	}).ChangesForPerson(),
	ankka.Post("/unmarked", func(context.Context, *ankka.Request, ankka.Unit) (string, error) { return "set", nil }),
)

// changeLeaves are routes over the service's own leaves that allow changes at the services named.
var changeLeaves = ankka.NewEndpoint("/change-leaves", ankka.AllowAll(),
	ankka.Post("/{project}/{name}", func(ctx context.Context, req *ankka.Request, reference string) (string, error) {
		at := ankka.ServiceRef{Project: req.Param("project"), Name: req.Param("name")}
		asked, err := ankka.AskLeave(ctx, ankka.LeaveTerms{ChangesAt: []ankka.ServiceRef{at}, Reference: reference})
		if err != nil {
			return "", err
		}
		return asked.Code, nil
	}),
	ankka.Get("/requests/{code}", func(ctx context.Context, req *ankka.Request) (string, error) {
		s, err := ankka.LeaveOutcome(ctx, req.Param("code"))
		return fmt.Sprint(s.State, " ", s.Allows, " ", s.Services), err
	}),
	ankka.Get("/changes/{leave}", func(ctx context.Context, req *ankka.Request) (string, error) {
		changes, err := ankka.LeaveChanges(ctx, req.Param("leave"))
		if err != nil {
			return "refused: " + err.Error(), nil
		}
		return fmt.Sprint(changes), nil
	}),
	ankka.Get("/tokens/{leave}", func(ctx context.Context, req *ankka.Request) (string, error) {
		token, err := ankka.LeaveToken(ctx, req.Param("leave"))
		if err != nil {
			return "refused: " + err.Error(), nil
		}
		return fmt.Sprint("a minute at most: ", time.Until(token.ExpiresAt) <= time.Minute+5*time.Second), nil
	}),
	ankka.Get("/projects/{leave}", func(ctx context.Context, req *ankka.Request) (string, error) {
		if _, err := ankka.ReadControlPlane(ctx, req.Param("leave"), "/projects"); err != nil {
			return "refused: " + err.Error(), nil
		}
		return "read", nil
	}),
)

// An authenticated endpoint, and routes over the service's own leaves.
var actingEndpoint = ankka.NewEndpoint("/acting", ankka.AllowAll(),
	ankka.Get("/who", whoAsks).ACL(ankka.Authenticate(ankka.Issuer("staff"))),
	ankka.Get("/mine", whoAsks).ACL(ankka.Authenticate(ankka.Issuer("staff"))).RefusesActing(),
	ankka.Post("/leaves", func(ctx context.Context, _ *ankka.Request, reference string) (string, error) {
		asked, err := ankka.AskLeave(ctx, ankka.LeaveTerms{Reference: reference})
		if err != nil {
			return "", err
		}
		return asked.Code, nil
	}),
	ankka.Get("/leaves/{code}", func(ctx context.Context, req *ankka.Request) (string, error) {
		s, err := ankka.LeaveOutcome(ctx, req.Param("code"))
		return strings.TrimSpace(fmt.Sprintf("%s %s", s.State, s.Person.Subject)), err
	}),
	ankka.Get("/tokens/{leave}", func(ctx context.Context, req *ankka.Request) (string, error) {
		if _, err := ankka.LeaveToken(ctx, req.Param("leave")); err != nil {
			return "refused: " + err.Error(), nil
		}
		return "a token", nil
	}),
	ankka.Get("/reads/{leave}", func(ctx context.Context, req *ankka.Request) (string, error) {
		reads, err := ankka.LeaveReads(ctx, req.Param("leave"))
		if err != nil {
			return "", err
		}
		project, err := ankka.ReadControlPlane(ctx, req.Param("leave"), "/projects/shop")
		if err != nil {
			return "", err
		}
		return fmt.Sprintf("%v %d %s", reads, project.Status, project.Body), nil
	}),
)

func TestAUnitKitAnswersAScriptedLeave(t *testing.T) {
	ctx := context.Background()
	k := testkit.EndpointWith(actingEndpoint,
		testkit.AnswerLeave("open", testkit.LeaveAnswer{Code: "WXYZ"}),
		testkit.AnswerLeave("refused", testkit.LeaveAnswer{Refused: &ankka.LeaveRefusedError{Code: ankka.Forbidden, Message: "leaves are off"}}),
		testkit.AnswerLeave("given", testkit.LeaveAnswer{
			Standing: ankka.LeaveStanding{State: ankka.LeaveGiven, Person: ankka.LeavePerson{Subject: "ada"}},
			Reads:    []ankka.LeaveReading{{Reading: "GET /projects/shop", Answered: 2}},
			ControlPlane: func(path string) (*ankka.ServiceResponse, error) {
				return &ankka.ServiceResponse{Status: 200, Body: []byte(path)}, nil
			},
		}))
	defer k.Close()
	if code := k.Post(ctx, "/acting/leaves", "open").Text(); code != "WXYZ" {
		t.Fatalf("asked, and was answered %q", code)
	}
	if got := k.Get(ctx, "/acting/leaves/WXYZ").Text(); got != "open" {
		t.Fatalf("the open leave read %q", got)
	}
	if got := k.Get(ctx, "/acting/leaves/"+k.Post(ctx, "/acting/leaves", "given").Text()).Text(); got != "given ada" {
		t.Fatalf("the given leave read %q", got)
	}
	if got := k.Get(ctx, "/acting/tokens/leave-given").Text(); got != "a token" {
		t.Fatalf("a token was answered %q", got)
	}
	if got := k.Get(ctx, "/acting/reads/leave-given").Text(); got != "[{GET /projects/shop 2 0}] 200 /projects/shop" {
		t.Fatalf("the reads were answered %q", got)
	}
	if r := k.Post(ctx, "/acting/leaves", "refused"); r.Failure == nil || !strings.Contains(r.Failure.Error(), "leaves are off") {
		t.Fatalf("the refused leave answered %+v", r)
	}
	if r := k.Post(ctx, "/acting/leaves", "unsaid"); r.Status != 500 || !strings.Contains(r.Text(), "AnswerLeave") {
		t.Fatalf("a leave the kit was not told of answered %+v", r)
	}
}

// features/leaves/local.feature, "the test kit is a person and an acting service in every language", the Go row.
func TestTheTestKitIsAPersonAndAnActingServiceInEveryLanguage(t *testing.T) {
	k := testkit.StartT(t, ankka.NewService(actingEndpoint), testkit.Env(map[string]string{
		"ANKKA_AUTH_ISSUERS":        "staff",
		"ANKKA_AUTH_STAFF_ISSUER":   "https://staff.invalid",
		"ANKKA_AUTH_STAFF_JWKS_URL": "https://staff.invalid/jwks.json",
		"ANKKA_AUTH_STAFF_AUDIENCE": "kit",
	}))
	ctx := t.Context()
	ada := k.PersonHeader("ada", "staff", func(p *ankka.Principal) {
		p.Name, p.Roles, p.Claims = "Ada", []string{"admin"}, map[string]string{"tier": "gold"}
	})
	smith := k.ActingHeader("ada", "staff", "meetings", "smith", "meeting-42")
	get := func(path string, who http.Header) *testkit.HTTPResponse {
		t.Helper()
		r, err := k.HTTP().Do(ctx, http.MethodGet, path, nil, who)
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	if r := get("/acting/who", ada); r.Text() != "ada Ada [admin] gold" {
		t.Fatalf("the person was answered %d %q", r.Status, r.Text())
	}
	if r := get("/acting/who", smith); r.Text() != "ada by meetings/smith leave-meeting-42 meeting-42 read" {
		t.Fatalf("the acting service was answered %d %q", r.Status, r.Text())
	}
	if r := get("/acting/who", nil); r.Status != http.StatusUnauthorized {
		t.Fatalf("nobody was answered %d %q", r.Status, r.Text())
	}
	if r := get("/acting/mine", smith); r.Status != http.StatusForbidden {
		t.Fatalf("a route that refuses acting services answered %d %q", r.Status, r.Text())
	}
	if r := get("/acting/mine", ada); r.Status != http.StatusOK {
		t.Fatalf("that route answered the person %d %q", r.Status, r.Text())
	}

	// The kit answers the leaves the service asks for: given, declined and ended.
	ask := func(reference string) *testkit.LeaveAsked {
		t.Helper()
		if r, err := k.HTTP().Post(ctx, "/acting/leaves", reference); err != nil || r.Status != 200 {
			t.Fatalf("asking answered %+v, %v\n%s", r, err, k.SidecarLogs(ctx))
		}
		asked, err := k.Leaves().Next(ctx)
		if err != nil || asked.Reference != reference {
			t.Fatalf("the kit was asked %+v, %v", asked, err)
		}
		return asked
	}
	first, second := ask("meeting-42"), ask("meeting-43")
	leave, err := k.Leaves().Give(ctx, first.Code, "ada")
	if err != nil {
		t.Fatal(err)
	}
	if err := k.Leaves().Decline(ctx, second.Code); err != nil {
		t.Fatal(err)
	}
	if a, b := get("/acting/leaves/"+first.Code, nil).Text(), get("/acting/leaves/"+second.Code, nil).Text(); a != "given ada" || b != "declined" {
		t.Fatalf("the service learned %q and %q", a, b)
	}
	if got := get("/acting/tokens/"+leave, nil).Text(); got != "a token" {
		t.Fatalf("a token under the leave: %q", got)
	}
	// Ended before a token was taken: one the sidecar holds is handed out until its life nears its end.
	ended, err := k.Leaves().Give(ctx, ask("meeting-44").Code, "ada")
	if err != nil {
		t.Fatal(err)
	}
	if err := k.Leaves().End(ctx, ended); err != nil {
		t.Fatal(err)
	}
	if got := get("/acting/tokens/"+ended, nil).Text(); got != "refused: the leave was ended by the person" {
		t.Fatalf("a token under an ended leave: %q", got)
	}
	if _, err := k.Leaves().Give(ctx, second.Code, "ada"); err == nil {
		t.Fatal("a declined leave was given")
	}
}

func TestAUnitKitAnswersAScriptedLeaveThatAllowsChanges(t *testing.T) {
	ctx := context.Background()
	given := ankka.LeaveStanding{State: ankka.LeaveGiven, Person: ankka.LeavePerson{Subject: "ada"}}
	orders := ankka.ServiceRef{Project: "shop", Name: "orders"}
	elsewhere := given
	elsewhere.Services = []ankka.ServiceRef{orders, {Project: "shop", Name: "stock"}}
	k := testkit.EndpointWith(changeLeaves,
		testkit.AnswerLeave("asked", testkit.LeaveAnswer{Standing: given,
			Changes: []ankka.ServiceChanges{{Service: orders, Answered: 2, Refused: 1}}}),
		testkit.AnswerLeave("said", testkit.LeaveAnswer{Code: "WXYZ", Standing: elsewhere}),
		testkit.AnswerLeave("read", testkit.LeaveAnswer{Code: "ABCD", Standing: given}))
	defer k.Close()
	code := k.Post(ctx, "/change-leaves/shop/orders", "asked").Text()
	for path, want := range map[string]string{
		"/requests/" + code:     "given change [shop/orders]",
		"/changes/leave-asked":  "[{shop/orders 2 1}]",
		"/tokens/leave-asked":   "a minute at most: true",
		"/projects/leave-asked": "refused: a leave that allows changes opens nothing of the control plane",
		"/requests/WXYZ":        "given change [shop/orders shop/stock]",
		"/changes/leave-said":   "[{shop/orders 0 0} {shop/stock 0 0}]",
		"/requests/ABCD":        "given read []",
		"/changes/leave-read":   "refused: no such leave",
		"/tokens/leave-read":    "a minute at most: false",
	} {
		if got := k.Get(ctx, "/change-leaves"+path).Text(); got != want {
			t.Errorf("%s answered %q, not %q", path, got, want)
		}
	}
}

func TestAUnitKitsPrincipalMayActUnderALeaveThatAllowsChanges(t *testing.T) {
	k := testkit.Endpoint(changing)
	defer k.Close()
	p := ankka.Principal{Subject: "ada", Issuer: "staff", Acting: &ankka.Acting{Project: "meetings", Service: "smith",
		Allows: ankka.LeaveAllowsChange, Services: []ankka.ServiceRef{{Project: "shop", Name: "orders"}}}}
	r := k.Do(context.Background(), testkit.Request{Method: http.MethodPost, Path: "/changing/marked", Principal: &p})
	if r.Text() != "changed at [shop/orders]" {
		t.Fatalf("answered %d %q", r.Status, r.Text())
	}
}

func TestTheTestKitIsAServiceThatMayChangeSomethingForAPerson(t *testing.T) {
	k := testkit.StartT(t, ankka.NewService(changing, changeLeaves), testkit.Env(map[string]string{
		"ANKKA_AUTH_ISSUERS":        "staff",
		"ANKKA_AUTH_STAFF_ISSUER":   "https://staff.invalid",
		"ANKKA_AUTH_STAFF_JWKS_URL": "https://staff.invalid/jwks.json",
		"ANKKA_AUTH_STAFF_AUDIENCE": "kit",
	}))
	ctx := t.Context()
	here, elsewhere := k.ServiceRef(), ankka.ServiceRef{Project: "shop", Name: "stock"}
	if here.String() != "local/service" {
		t.Fatalf("the service under test is %s", here)
	}
	smith := func(opts ...testkit.ActingOption) http.Header {
		return k.ActingHeader("ada", "staff", "meetings", "smith", "meeting-42", opts...)
	}
	do := func(method, path string, who http.Header) *testkit.HTTPResponse {
		t.Helper()
		r, err := k.HTTP().Do(ctx, method, path, nil, who)
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	const (
		unnamed  = "the leave does not name this service"
		unmarked = "this route is not marked as changing for a person"
		readOnly = "the leave is read only"
	)
	for name, c := range map[string]struct {
		who          http.Header
		method, path string
		status       int
		says         string
	}{
		"marked, named":             {smith(testkit.ChangesAt(elsewhere, here)), "POST", "/changing/marked", 200, "changed at [shop/stock local/service]"},
		"marked, another named":     {smith(testkit.ChangesAt(elsewhere)), "POST", "/changing/marked", 403, unnamed},
		"a GET, another named":      {smith(testkit.ChangesAt(elsewhere)), "GET", "/changing/", 403, unnamed},
		"a GET, named":              {smith(testkit.ChangesAt(here)), "GET", "/changing/", 200, "ada by meetings/smith"},
		"unmarked, named":           {smith(testkit.ChangesAt(here)), "POST", "/changing/unmarked", 403, unmarked},
		"marked, a read-only leave": {smith(), "POST", "/changing/marked", 403, readOnly},
		"marked, the person":        {k.PersonHeader("ada", "staff"), "POST", "/changing/marked", 200, "changed"},
	} {
		if r := do(c.method, c.path, c.who); r.Status != c.status || !strings.Contains(r.Text(), c.says) {
			t.Errorf("%s: answered %d %q", name, r.Status, r.Text())
		}
	}

	ask := func(reference string) *testkit.LeaveAsked {
		t.Helper()
		if r, err := k.HTTP().Post(ctx, "/change-leaves/"+here.String(), reference); err != nil || r.Status != 200 {
			t.Fatalf("asking answered %+v, %v\n%s", r, err, k.SidecarLogs(ctx))
		}
		asked, err := k.Leaves().Next(ctx)
		if err != nil || asked.Reference != reference || asked.Allows != ankka.LeaveAllowsChange || !slices.Equal(asked.Services, []ankka.ServiceRef{here}) {
			t.Fatalf("the kit was asked %+v, %v", asked, err)
		}
		return asked
	}
	learned := func(path string) string { t.Helper(); return do("GET", "/change-leaves"+path, nil).Text() }
	first, second, third := ask("meeting-42"), ask("meeting-43"), ask("meeting-44")
	leave, err := k.Leaves().Give(ctx, first.Code, "ada")
	if err != nil {
		t.Fatal(err)
	}
	if err := k.Leaves().Decline(ctx, second.Code); err != nil {
		t.Fatal(err)
	}
	ended, err := k.Leaves().Give(ctx, third.Code, "ada")
	if err != nil {
		t.Fatal(err)
	}
	if err := k.Leaves().End(ctx, ended); err != nil {
		t.Fatal(err)
	}
	for path, want := range map[string]string{
		"/requests/" + first.Code:  "given change [local/service]",
		"/requests/" + second.Code: "declined  []",
		"/tokens/" + leave:         "a minute at most: true",
		"/tokens/" + ended:         "refused: the leave was ended by the person",
		"/projects/" + leave:       "refused: a leave that allows changes opens nothing of the control plane",
		"/changes/" + leave:        "[{local/service 0 0}]",
	} {
		if got := learned(path); got != want {
			t.Errorf("%s answered %q, not %q", path, got, want)
		}
	}

	// What is asked of the service under that leave is counted, and told some ten seconds later.
	under := k.PersonHeader("ada", "staff", func(p *ankka.Principal) {
		p.Acting = &ankka.Acting{Project: "local", Service: "service", Leave: leave, Reference: "meeting-42",
			Allows: ankka.LeaveAllowsChange, Services: []ankka.ServiceRef{here}}
	})
	if r := do("POST", "/changing/marked", under); r.Status != 200 {
		t.Fatalf("a change under the leave answered %d %q", r.Status, r.Text())
	}
	if r := do("POST", "/changing/marked?taken=yes", under); r.Status != 409 {
		t.Fatalf("a change refused under the leave answered %d %q", r.Status, r.Text())
	}
	const counted = "[{local/service 1 1}]"
	for deadline := time.Now().Add(time.Minute); learned("/changes/"+leave) != counted; time.Sleep(500 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("the counts are %q, not %q", learned("/changes/"+leave), counted)
		}
	}
}
