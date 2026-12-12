import type { PageResponse } from '@/types/listing'
import type {
  AmenityDTO,
  AmenityCreateRequest,
  AmenityUpdateRequest,
  ParkingSpotDTO,
  ParkingSpotCreateRequest,
  ParkingSpotUpdateRequest,
  ParkingSpotBulkCreateRequest,
  BookingRequestDTO,
  BookingDetailDTO,
  BookingCreateRequest,
  DecisionRequest,
  MyFacilitiesDTO,
  BookingResourceType,
  BookingQuoteDTO,
  BookingRequestStatus,
  ParkingBuildingSummaryDTO,
} from '@/types/facility'

// Auth is injected by the Next.js middleware for every /api/proxy/* request
// (see src/proxy.ts) — no Authorization header needed here.
const AMENITIES = '/api/proxy/v1/amenities'
const SPOTS = '/api/proxy/v1/parking-spots'
const BOOKINGS = '/api/proxy/v1/bookings'
const FACILITIES = '/api/proxy/v1/facilities'

/** Backend's cap on spotNumbers per bulk-create request (ParkingSpotBulkCreateRequest). */
export const MAX_BULK_SPOT_NUMBERS = 500

const JSON_HEADERS = { 'Content-Type': 'application/json' }

/**
 * Error carrying the HTTP status so callers can branch on 409 (spot held) / 400.
 * `message` is always a safe, displayable string (parsed from the backend's
 * `{error, message, status}` JSON shape, never raw HTML/JSON); the original
 * response text is kept on `body` for debugging.
 */
export class ApiError extends Error {
  constructor(public status: number, message: string, public body?: string) {
    super(message)
    this.name = 'ApiError'
  }
}

/**
 * Extracts a safe, displayable message from a response body. Most handlers
 * use the `{error: true, message, status}` shape; a proxy failure (e.g. a
 * 502) can instead return raw HTML, so JSON parsing is attempted first.
 *
 * The string-`error` fallback exists specifically for
 * `GlobalExceptionHandler.handleSlotConflict`'s 409 shape (`{error:
 * "<message>", nextAvailableSlot}`, no `message` key — see
 * CreateMeetingModal's own 409 handling, which reads `err.error` for the
 * same reason). Other handlers also put non-message values in `error` —
 * `true` for the standard shape above, or a machine code like
 * `"validation_failed"` for `handleBulkAttach` — so this fallback is only
 * safe because none of facilities.ts's routes are wired to throw those
 * today. If one ever is, this needs a narrower check than "any string
 * `error`", not a blanket read of it as a message.
 *
 * Any other shape (or a JSON-parse failure) falls back to a generic,
 * synthesized message — the raw text is never surfaced to callers
 * directly.
 */
function parseErrorMessage(text: string, status: number): string {
  if (text) {
    try {
      const parsed: unknown = JSON.parse(text)
      if (parsed && typeof parsed === 'object') {
        const body = parsed as { message?: unknown; error?: unknown }
        if (typeof body.message === 'string') return body.message
        if (typeof body.error === 'string') return body.error
      }
    } catch {
      // Not JSON (e.g. a proxy 502 HTML page) — fall through to the generic message.
    }
  }
  return `Request failed (status ${status})`
}

async function handle<T>(res: Response): Promise<T> {
  const text = await res.text().catch(() => '')
  if (!res.ok) {
    throw new ApiError(res.status, parseErrorMessage(text, res.status), text)
  }
  // 204 No Content (or any other empty-bodied success response) has nothing to parse.
  if (res.status === 204 || !text) {
    return undefined as T
  }
  return JSON.parse(text) as T
}

async function handleVoid(res: Response): Promise<void> {
  const text = await res.text().catch(() => '')
  if (!res.ok) {
    throw new ApiError(res.status, parseErrorMessage(text, res.status), text)
  }
}

/**
 * Throws an ApiError (parsed via parseErrorMessage) when a raw fetch
 * response isn't ok; resolves without consuming the body otherwise, so
 * callers using a plain `fetch` for an endpoint this module doesn't wrap
 * (e.g. /v1/leases/my-leases) can still call `res.json()` themselves
 * afterward. Unlike `handleVoid`, the body is only read on the error path.
 */
export async function throwIfNotOk(res: Response): Promise<void> {
  if (res.ok) return
  const text = await res.text().catch(() => '')
  throw new ApiError(res.status, parseErrorMessage(text, res.status), text)
}

// ─── Amenities (admin) ───────────────────────────────────────────────────────

export async function fetchAmenities(
  propertyId: string,
  page = 0,
  size = 10
): Promise<PageResponse<AmenityDTO>> {
  const q = new URLSearchParams({ propertyId, page: String(page), size: String(size) })
  return handle(await fetch(`${AMENITIES}?${q}`))
}

export async function createAmenity(body: AmenityCreateRequest): Promise<AmenityDTO> {
  return handle(
    await fetch(AMENITIES, { method: 'POST', headers: JSON_HEADERS, body: JSON.stringify(body) })
  )
}

export async function updateAmenity(id: string, body: AmenityUpdateRequest): Promise<AmenityDTO> {
  return handle(
    await fetch(`${AMENITIES}/${id}`, { method: 'PUT', headers: JSON_HEADERS, body: JSON.stringify(body) })
  )
}

export async function deactivateAmenity(id: string): Promise<void> {
  return handleVoid(await fetch(`${AMENITIES}/${id}`, { method: 'DELETE' }))
}

// ─── Parking spots (admin) ───────────────────────────────────────────────────

export async function fetchParkingSpots(
  propertyId: string,
  page = 0,
  size = 10
): Promise<PageResponse<ParkingSpotDTO>> {
  const q = new URLSearchParams({ propertyId, page: String(page), size: String(size) })
  return handle(await fetch(`${SPOTS}?${q}`))
}

/**
 * Changeset 219: the bays a contract may rent as additional parking over [from, to] —
 * not attached to a unit, not for visitors, not booked over those dates. `leaseId`
 * keeps the bays a draft being edited already holds in the list.
 */
export async function fetchContractBays(
  propertyId: string,
  from: string,
  to: string,
  leaseId?: string | null
): Promise<ParkingSpotDTO[]> {
  const q = new URLSearchParams({ propertyId, from, to })
  if (leaseId) q.set('leaseId', leaseId)
  return handle(await fetch(`${SPOTS}/available-for-contract?${q}`))
}

export async function createParkingSpot(body: ParkingSpotCreateRequest): Promise<ParkingSpotDTO> {
  return handle(
    await fetch(SPOTS, { method: 'POST', headers: JSON_HEADERS, body: JSON.stringify(body) })
  )
}

export async function bulkCreateParkingSpots(
  body: ParkingSpotBulkCreateRequest
): Promise<ParkingSpotDTO[]> {
  return handle(
    await fetch(`${SPOTS}/bulk`, { method: 'POST', headers: JSON_HEADERS, body: JSON.stringify(body) })
  )
}

export async function updateParkingSpot(
  id: string,
  body: ParkingSpotUpdateRequest
): Promise<ParkingSpotDTO> {
  return handle(
    await fetch(`${SPOTS}/${id}`, { method: 'PUT', headers: JSON_HEADERS, body: JSON.stringify(body) })
  )
}

/**
 * Attach a bay to a unit (`unitId`) or detach it (`null`). Refusals are coded
 * 400s (`parking.attachHasBookings`, `parking.attachUnitOutsideBay`); a unit
 * that doesn't exist is a 404.
 */
export async function setParkingSpotAttachment(
  id: string,
  unitId: string | null
): Promise<ParkingSpotDTO> {
  return handle(
    await fetch(`${SPOTS}/${id}/attachment`, { method: 'PUT', headers: JSON_HEADERS, body: JSON.stringify({ unitId }) })
  )
}

/** A unit as `GET /v1/units/property/{id}` returns it (only the fields the attachment picker reads). */
export interface PropertyUnitRow {
  id: string
  unitNumber: string
  building?: { id: string } | null
}

/** Every unit of a property, for the bay's "Attached unit" picker. */
export async function fetchPropertyUnits(propertyId: string): Promise<PropertyUnitRow[]> {
  return handle(await fetch(`/api/proxy/v1/units/property/${encodeURIComponent(propertyId)}`))
}

/** The Parking tab's per-building counts: attached, available, handicap, visitor, EV. */
export async function fetchParkingBuildingSummary(propertyId: string): Promise<ParkingBuildingSummaryDTO[]> {
  const q = new URLSearchParams({ propertyId })
  return handle(await fetch(`${SPOTS}/summary/buildings?${q}`))
}

export async function deactivateParkingSpot(id: string): Promise<void> {
  return handleVoid(await fetch(`${SPOTS}/${id}`, { method: 'DELETE' }))
}

// ─── Bookings (admin inbox) ──────────────────────────────────────────────────

export interface BookingFilters {
  propertyId?: string
  status?: BookingRequestStatus
  resourceType?: BookingResourceType
  page?: number
  size?: number
}

export async function fetchBookings(
  filters: BookingFilters
): Promise<PageResponse<BookingRequestDTO>> {
  const q = new URLSearchParams()
  if (filters.propertyId) q.set('propertyId', filters.propertyId)
  if (filters.status) q.set('status', filters.status)
  if (filters.resourceType) q.set('resourceType', filters.resourceType)
  if (filters.page !== undefined) q.set('page', String(filters.page))
  if (filters.size !== undefined) q.set('size', String(filters.size))
  return handle(await fetch(`${BOOKINGS}?${q}`))
}

export async function fetchBooking(id: string): Promise<BookingDetailDTO> {
  return handle(await fetch(`${BOOKINGS}/${id}`))
}

/** Throws ApiError with status 409 when the parking spot is already APPROVED elsewhere. */
export async function approveBooking(id: string, body: DecisionRequest): Promise<BookingRequestDTO> {
  return handle(
    await fetch(`${BOOKINGS}/${id}/approve`, {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(body),
    })
  )
}

export async function rejectBooking(id: string, body: DecisionRequest): Promise<BookingRequestDTO> {
  return handle(
    await fetch(`${BOOKINGS}/${id}/reject`, {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(body),
    })
  )
}

/**
 * Follow-up ruling R12: the office cancels an APPROVED amenity booking (reason required).
 * Its fee is reversed; a fee the renter already paid stays on their account as a credit.
 */
export async function staffCancelBooking(id: string, body: DecisionRequest): Promise<BookingRequestDTO> {
  return handle(
    await fetch(`${BOOKINGS}/${id}/staff-cancel`, {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(body),
    })
  )
}

/** Admin OR the owning renter; APPROVED parking only. */
export async function releaseBooking(id: string): Promise<BookingRequestDTO> {
  return handle(await fetch(`${BOOKINGS}/${id}/release`, { method: 'POST' }))
}

// ─── Renter side ─────────────────────────────────────────────────────────────

export async function fetchMyFacilities(): Promise<MyFacilitiesDTO> {
  return handle(await fetch(`${FACILITIES}/my`))
}

/** Idempotent: an existing PENDING request by the caller for the same resource is returned. */
export async function createBooking(body: BookingCreateRequest): Promise<BookingRequestDTO> {
  return handle(
    await fetch(BOOKINGS, { method: 'POST', headers: JSON_HEADERS, body: JSON.stringify(body) })
  )
}

export async function fetchMyBookings(): Promise<BookingRequestDTO[]> {
  return handle(await fetch(`${BOOKINGS}/my`))
}

export async function cancelBooking(id: string): Promise<BookingRequestDTO> {
  return handle(await fetch(`${BOOKINGS}/${id}/cancel`, { method: 'POST' }))
}

// ─── Bulk spot-number entry parser ───────────────────────────────────────────

/**
 * Parses comma/semicolon/newline-separated spot numbers (comma for typed
 * entry, semicolon/newline for spreadsheet-paste input) with numeric range
 * expansion.
 *   "B1-05, B1-06"  -> ["B1-05", "B1-06"]        (prefixes differ around the dash → literal)
 *   "P10-P20"       -> ["P10", "P11", ..., "P20"] (same prefix both sides → expanded)
 *   "10-12"         -> ["10", "11", "12"]
 *   "A1\nA2;A3"     -> ["A1", "A2", "A3"]
 * Zero-padding of the start bound is preserved ("P08-P10" -> P08, P09, P10).
 * A range that would expand to more than MAX_BULK_SPOT_NUMBERS entries —
 * the backend's spotNumbers cap — is kept literal to guard against typos.
 * Duplicates are removed; order of first appearance is kept.
 */
export function parseSpotNumbers(input: string): string[] {
  const out: string[] = []
  for (const raw of input.split(/[,;\n]/)) {
    const entry = raw.trim()
    if (!entry) continue
    const m = entry.match(/^(.*?)(\d+)\s*-\s*(.*?)(\d+)$/)
    if (m && m[1] === m[3]) {
      const prefix = m[1]
      const start = parseInt(m[2], 10)
      const end = parseInt(m[4], 10)
      const width = m[2].length
      if (end >= start && end - start < MAX_BULK_SPOT_NUMBERS) {
        for (let n = start; n <= end; n++) {
          out.push(`${prefix}${String(n).padStart(width, '0')}`)
        }
        continue
      }
    }
    out.push(entry)
  }
  return Array.from(new Set(out))
}

/** The server's fee quote for a bay or amenity and dates: the month/day maths and VAT live there only. */
export async function fetchBookingQuote(params: {
  resourceType: BookingResourceType
  resourceId: string
  start?: string
  end?: string
  from?: string
  to?: string
  /** Staff quoting for a renter: the VAT then follows that renter's lease on the unit. */
  unitId?: string
  renterUserId?: string
}): Promise<BookingQuoteDTO> {
  const q = new URLSearchParams({ resourceType: params.resourceType, resourceId: params.resourceId })
  for (const k of ['start', 'end', 'from', 'to', 'unitId', 'renterUserId'] as const) {
    if (params[k]) q.set(k, params[k]!)
  }
  return handle(await fetch(`${BOOKINGS}/quote?${q.toString()}`))
}

/** Staff book for a renter: created and approved at once, the fee posted. 201 with the approved booking. */
export async function createBookingOnBehalf(body: {
  booking: BookingCreateRequest
  renterUserId: string
}): Promise<BookingRequestDTO> {
  return handle(
    await fetch(`${BOOKINGS}/on-behalf`, { method: 'POST', headers: JSON_HEADERS, body: JSON.stringify(body) })
  )
}
