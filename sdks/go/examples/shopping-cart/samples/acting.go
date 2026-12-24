package samples

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"time"

	ankka "github.com/ankka-cloud/ankka-go"
)

// ── a service acting for a person ──

// OrdersEndpoint is a person's orders, which a service the person gave a leave may read for them.
var OrdersEndpoint = ankka.NewEndpoint("/orders", ankka.Authenticate(ankka.Issuer("corp")),
	// docs:start acting-service
	// The principal is the person whoever sent the request; Acting is the service that sent it for
	// them, and nil when they sent it themselves.
	ankka.Get("/", func(_ context.Context, req *ankka.Request) (string, error) {
		person := req.Principal
		if by := person.Acting; by != nil {
			return fmt.Sprintf("the orders of %s, for %s/%s (%s)",
				person.Subject, by.Project, by.Service, by.Reference), nil
		}
		return "the orders of " + person.Subject, nil
	}),
	// docs:end acting-service
	// docs:start acting-marks
	// A read-only leave opens a GET. This POST only reads, and says so, so a leave opens it too.
	ankka.Post("/search", func(_ context.Context, req *ankka.Request, term string) (string, error) {
		return req.Principal.Subject + "'s orders of " + term, nil
	}).OnlyReads(),
	// Answered to the person alone: a service acting for them is refused, and no handler runs.
	ankka.Get("/addresses", func(_ context.Context, req *ankka.Request) (string, error) {
		return "the addresses of " + req.Principal.Subject, nil
	}).RefusesActing(),
	// docs:end acting-marks
)

// MeetingsEndpoint is an assistant's, which reads a person's orders during a meeting.
var MeetingsEndpoint = ankka.NewEndpoint("/meetings", ankka.AllowAll(),
	// docs:start acting-leaves
	// Ask for a leave, and show the person the code to answer. The reference is this service's own
	// word for what the leave is for.
	ankka.Post("/{meeting}/leave", func(ctx context.Context, req *ankka.Request, _ ankka.Unit) (string, error) {
		asked, err := ankka.AskLeave(ctx, ankka.LeaveTerms{Reference: req.Param("meeting"), Lasts: time.Hour})
		if err != nil {
			return "", err
		}
		return asked.Code, nil
	}),
	// What became of it: the leave, once the person has given it.
	ankka.Get("/leaves/{code}", func(ctx context.Context, req *ankka.Request) (string, error) {
		standing, err := ankka.LeaveOutcome(ctx, req.Param("code"))
		if err != nil {
			return "", err
		}
		if standing.State != ankka.LeaveGiven {
			return string(standing.State), nil
		}
		return standing.Leave, nil
	}),
	// Call another service as the person. A leave that has ended is refused, saying how it ended.
	ankka.Get("/orders/{leave}", func(ctx context.Context, req *ankka.Request) (string, error) {
		answer, err := ankka.CallServiceUnder(ctx, req.Param("leave"), "orders",
			ankka.ServiceRequest{Method: http.MethodGet, Path: "/orders/"})
		var refused *ankka.LeaveRefusedError
		if errors.As(err, &refused) {
			return "", &ankka.HttpProblem{Status: http.StatusConflict, Message: refused.Message}
		}
		if err != nil {
			return "", err
		}
		return string(answer.Body), nil
	}),
	// End it when the work is done, rather than leave it to its bound.
	ankka.Delete("/leaves/{leave}", func(ctx context.Context, req *ankka.Request) (ankka.Done, error) {
		return ankka.Done{}, ankka.EndLeave(ctx, req.Param("leave"))
	}),
	// docs:end acting-leaves
)
