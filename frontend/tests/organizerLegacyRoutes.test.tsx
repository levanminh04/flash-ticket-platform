import { afterEach, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { MemoryRouter, Route, Routes, useLocation, useNavigate } from "react-router-dom";
import * as AppModule from "../src/App";
import OrganizerEventSeatingPage from "../src/pages/Organizer/OrganizerEventSeatingPage";

vi.mock("../src/lib/keycloak", () => ({ default: {} }));
vi.mock("@react-keycloak/web", () => ({ ReactKeycloakProvider: () => null, useKeycloak: () => ({ initialized: true, keycloak: {} }) }));
vi.mock("../src/components/layout/Navbar", () => ({ default: () => null }));
vi.mock("../src/components/chatbot/FloatingChatbot", () => ({ default: () => null }));
vi.mock("../src/components/chatbot/AssistantConversationProvider", () => ({ AssistantConversationProvider: () => null }));
vi.mock("../src/pages/Home/HomePage", () => ({ default: () => null }));
vi.mock("../src/pages/Organizer/OrganizerEventCreatePage", () => ({ default: () => <div>Current editor</div> }));
vi.mock("../src/pages/Organizer/OrganizerMediaPage", () => ({ default: () => <div>Global media</div> }));
vi.mock("../src/pages/Organizer/OrganizerTicketTypesPage", () => ({ default: () => <div>Obsolete tickets</div> }));
vi.mock("../src/pages/Organizer/OrganizerLayoutPage", () => ({ default: () => <div>Obsolete layout</div> }));
vi.mock("../src/pages/Organizer/OrganizerSeatMapPage", () => ({ default: () => <div>Seat map editor</div> }));

afterEach(cleanup);
function Location() {
  const location = useLocation();
  const navigate = useNavigate();
  return <><output data-testid="location">{location.pathname + location.search}</output><button onClick={() => navigate(-1)}>Back</button></>;
}
function mount(path: string) {
  // Namespace lookup permits a clear RED before the named export exists.
  const AppRoutes = (AppModule as unknown as { AppRoutes?: () => JSX.Element }).AppRoutes;
  expect(AppRoutes, "AppRoutes must expose the real route wiring").toBeTypeOf("function");
  render(<MemoryRouter initialEntries={["/previous", path]}><Location />{AppRoutes && <AppRoutes />}</MemoryRouter>);
}
it.each([["ticket-types", "tickets"], ["layout", "sectors"], ["media", "media"]])("redirects %s to editor without mounting the obsolete screen", async (path, step) => {
  mount(`/organizer/events/owned-event/${path}`);
  await screen.findByText("Current editor");
  expect(screen.getByTestId("location").textContent).toBe(`/organizer/events/owned-event/edit?step=${step}`);
  expect(screen.queryByText(/Obsolete/)).toBeNull();
  expect(screen.queryByText("Global media")).toBeNull();
});
it("preserves harmless context, strips legacy commands and replaces history", async () => {
  mount("/organizer/events/owned-event/layout?context=return&step=review&setup=SEAT_MAP&setupMode=SEAT_MAP&mode=SEAT_MAP&create=1&sector=old&sectorId=old&phase=sectors");
  await screen.findByText("Current editor");
  expect(screen.getByTestId("location").textContent).toBe("/organizer/events/owned-event/edit?context=return&step=sectors");
  fireEvent.click(screen.getByText("Back"));
  await waitFor(() => expect(screen.getByTestId("location").textContent).toBe("/previous"));
});
it.each(["media", "pricing", "tickets", "review", "unknown", ""])("preserves configure-seating mapping for %s", async (step) => {
  const expected = step === "media" ? "media" : step === "pricing" || step === "tickets" ? "tickets" : step === "review" ? "review" : "sectors";
  mount(`/organizer/events/owned-event/configure-seating${step ? `?step=${step}` : ""}`);
  await screen.findByText("Current editor");
  expect(screen.getByTestId("location").textContent).toBe(`/organizer/events/owned-event/edit?step=${expected}`);
});
it.each(["/organizer/events/new", "/organizer/events/owned-event/edit"])("keeps current editor at %s", async path => {
  mount(path); await screen.findByText("Current editor");
  expect(screen.getByTestId("location").textContent).toBe(path);
});
it("opens the seat map editor from the sectors step", async () => {
  mount("/organizer/events/owned-event/seat-map?phase=sectors");
  await screen.findByText("Seat map editor");
  expect(screen.getByTestId("location").textContent).toBe("/organizer/events/owned-event/seat-map?phase=sectors");
});
it("keeps global media unchanged", async () => { mount("/organizer/media"); await screen.findByText("Global media"); });
it("redirects missing eventId to the event list", async () => {
  render(<MemoryRouter initialEntries={["/missing"]}><Location /><Routes><Route path="/missing" element={<OrganizerEventSeatingPage />} /><Route path="/organizer/events" element={<div>Event list</div>} /></Routes></MemoryRouter>);
  await screen.findByText("Event list");
  expect(screen.getByTestId("location").textContent).toBe("/organizer/events");
});
