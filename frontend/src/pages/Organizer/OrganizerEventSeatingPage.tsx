import { Navigate, useParams, useSearchParams } from "react-router-dom";

export default function OrganizerEventSeatingPage({
  destinationStep,
}: { destinationStep?: "media" | "sectors" | "tickets" } = {}) {
  const { eventId } = useParams<{ eventId: string }>();
  const [searchParams] = useSearchParams();

  if (!eventId) {
    return <Navigate to="/organizer/events" replace />;
  }

  const rawStep = searchParams.get("step");
  const mappedStep =
    rawStep === "media"
      ? "media"
      : rawStep === "pricing" || rawStep === "tickets"
      ? "tickets"
      : rawStep === "review"
      ? "review"
      : "sectors";

  const nextParams = destinationStep ? new URLSearchParams(searchParams) : new URLSearchParams();
  if (destinationStep) {
    // URL cũ chỉ chọn bước editor, không mang theo lệnh mở/tạo cấu hình cũ.
    for (const key of ["setup", "setupMode", "mode", "create", "sector", "sectorId", "phase"]) {
      nextParams.delete(key);
    }
  }
  nextParams.set("step", destinationStep ?? mappedStep);

  return <Navigate to={`/organizer/events/${eventId}/edit?${nextParams}`} replace />;
}
