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
	// docs:start acting-change-route
	// Places an order as the person. A leave that allows changes opens it when it names this service,
	// because the route says so: without the mark, only the person could call it.
	ankka.Post("/", func(_ context.Context, req *ankka.Request, product string) (string, error) {
		return fmt.Sprintf("ordered %s for %s", product, req.Principal.Subject), nil
	}).ChangesForPerson(),
	// docs:end acting-change-route
)

// docs:start acting-leaves

// givenByCaller is the leave given under a code, to the person who gave it and to nobody else.
func givenByCaller(ctx context.Context, req *ankka.Request) (string, error) {
	standing, err := ankka.LeaveOutcome(ctx, req.Param("code"))
	if err != nil {
		return "", err
	}
	if standing.State != ankka.LeaveGiven || standing.Person.Subject != req.Principal.Subject {
		return "", &ankka.HttpProblem{Status: http.StatusForbidden, Message: "you gave no leave under this code"}
	}
	return standing.Leave, nil
}

// MeetingsEndpoint is an assistant's, which reads a person's orders during a meeting.
var MeetingsEndpoint = ankka.NewEndpoint("/meetings", ankka.Authenticate(ankka.Issuer("corp")),
	// Ask for a leave, and show the person the code to answer. The reference is this service's own
	// word for what the leave is for.
	ankka.Post("/{meeting}/leave", func(ctx context.Context, req *ankka.Request, _ ankka.Unit) (string, error) {
		asked, err := ankka.AskLeave(ctx, ankka.LeaveTerms{Reference: req.Param("meeting"), Lasts: time.Hour})
		if err != nil {
			return "", err
		}
		return asked.Code, nil
	}),
	// What became of it: given, once the person has answered it.
	ankka.Get("/leaves/{code}", func(ctx context.Context, req *ankka.Request) (string, error) {
		standing, err := ankka.LeaveOutcome(ctx, req.Param("code"))
		return string(standing.State), err
	}),
	// Call another service as the person. A leave that has ended is refused, saying how it ended.
	ankka.Get("/orders/{code}", func(ctx context.Context, req *ankka.Request) (string, error) {
		leave, err := givenByCaller(ctx, req)
		if err != nil {
			return "", err
		}
		answer, err := ankka.CallServiceUnder(ctx, leave, "orders",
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
	ankka.Delete("/leaves/{code}", func(ctx context.Context, req *ankka.Request) (ankka.Done, error) {
		leave, err := givenByCaller(ctx, req)
		if err != nil {
			return ankka.Done{}, err
		}
		return ankka.Done{}, ankka.EndLeave(ctx, leave)
	}),
)

// docs:end acting-leaves

// docs:start acting-change-ask

// orders is the service a leave names, by its project and its name there.
var orders = ankka.ServiceRef{Project: "shop", Name: "orders"}

// ErrandsEndpoint is an assistant's, which places orders for a person.
var ErrandsEndpoint = ankka.NewEndpoint("/errands", ankka.Authenticate(ankka.Issuer("corp")),
	// Ask to change what the person may at the orders service, and nowhere else.
	ankka.Post("/{errand}/leave", func(ctx context.Context, req *ankka.Request, _ ankka.Unit) (string, error) {
		asked, err := ankka.AskLeave(ctx, ankka.LeaveTerms{
			ChangesAt: []ankka.ServiceRef{orders}, Reference: req.Param("errand"), Lasts: 10 * time.Minute})
		if err != nil {
			return "", err
		}
		return asked.Code, nil
	}),
	// Place an order as the person, once they have given the leave.
	ankka.Post("/orders/{code}", func(ctx context.Context, req *ankka.Request, product string) (string, error) {
		leave, err := givenByCaller(ctx, req)
		if err != nil {
			return "", err
		}
		answer, err := ankka.CallServiceUnder(ctx, leave, orders.Name, ankka.ServiceRequest{
			Project: orders.Project, Method: http.MethodPost, Path: "/orders/",
			ContentType: "text/plain", Body: []byte(product)})
		if err != nil {
			return "", err
		}
		if answer.Status != http.StatusOK {
			return "", &ankka.HttpProblem{Status: answer.Status, Message: string(answer.Body)}
		}
		return string(answer.Body), nil
	}),
	// How often the orders service made a change under the leave, and how often it was refused.
	ankka.Get("/changes/{code}", func(ctx context.Context, req *ankka.Request) (string, error) {
		leave, err := givenByCaller(ctx, req)
		if err != nil {
			return "", err
		}
		changes, err := ankka.LeaveChanges(ctx, leave)
		if err != nil {
			return "", err
		}
		at := changes[0]
		return fmt.Sprintf("%s: %d made, %d refused", at.Service, at.Answered, at.Refused), nil
	}),
)

// docs:end acting-change-ask
