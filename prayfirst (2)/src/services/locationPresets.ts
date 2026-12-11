import tzlookup from 'tz-lookup';
import type { LocationConfig } from '../types/prayfirst';

export interface CityPreset {
  label: string;
  latitude: number;
  longitude: number;
  timezone: string;
}

export const GLOBAL_CITY_PRESETS: CityPreset[] = [
  { label: 'Makkah, Saudi Arabia', latitude: 21.4225, longitude: 39.8262, timezone: 'Asia/Riyadh' },
  { label: 'Madinah, Saudi Arabia', latitude: 24.4672, longitude: 39.6111, timezone: 'Asia/Riyadh' },
  { label: 'London, United Kingdom', latitude: 51.5074, longitude: -0.1278, timezone: 'Europe/London' },
  { label: 'New York, NY, USA', latitude: 40.7128, longitude: -74.006, timezone: 'America/New_York' },
  { label: 'Chicago, IL, USA', latitude: 41.8781, longitude: -87.6298, timezone: 'America/Chicago' },
  { label: 'Los Angeles, CA, USA', latitude: 34.0522, longitude: -118.2437, timezone: 'America/Los_Angeles' },
  { label: 'Toronto, Canada', latitude: 43.6532, longitude: -79.3832, timezone: 'America/Toronto' },
  { label: 'Istanbul, Turkey', latitude: 41.0082, longitude: 28.9784, timezone: 'Europe/Istanbul' },
  { label: 'Cairo, Egypt', latitude: 30.0444, longitude: 31.2357, timezone: 'Africa/Cairo' },
  { label: 'Dubai, UAE', latitude: 25.2048, longitude: 55.2708, timezone: 'Asia/Dubai' },
  { label: 'Karachi, Pakistan', latitude: 24.8607, longitude: 67.0011, timezone: 'Asia/Karachi' },
  { label: 'Lahore, Pakistan', latitude: 31.5204, longitude: 74.3587, timezone: 'Asia/Karachi' },
  { label: 'Islamabad, Pakistan', latitude: 33.6844, longitude: 73.0479, timezone: 'Asia/Karachi' },
  { label: 'Dhaka, Bangladesh', latitude: 23.8103, longitude: 90.4125, timezone: 'Asia/Dhaka' },
  { label: 'Kuala Lumpur, Malaysia', latitude: 3.139, longitude: 101.6869, timezone: 'Asia/Kuala_Lumpur' },
  { label: 'Jakarta, Indonesia', latitude: -6.2088, longitude: 106.8456, timezone: 'Asia/Jakarta' },
  { label: 'Singapore', latitude: 1.3521, longitude: 103.8198, timezone: 'Asia/Singapore' },
  { label: 'Paris, France', latitude: 48.8566, longitude: 2.3522, timezone: 'Europe/Paris' },
  { label: 'Berlin, Germany', latitude: 52.52, longitude: 13.405, timezone: 'Europe/Berlin' },
  { label: 'Sydney, Australia', latitude: -33.8688, longitude: 151.2093, timezone: 'Australia/Sydney' },
];

const validZoneCache = new Map<string, boolean>();
const timezoneFormatterCheck = (zone: string): boolean => {
  const cached = validZoneCache.get(zone);
  if (cached !== undefined) return cached;
  try {
    new Intl.DateTimeFormat('en-US', { timeZone: zone }).format(0);
    validZoneCache.set(zone, true);
    return true;
  } catch {
    validZoneCache.set(zone, false);
    return false;
  }
};

export function detectBrowserTimezone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
  } catch {
    return 'UTC';
  }
}

export function resolveTimezoneForCoordinates(
  latitude: number,
  longitude: number,
  fallbackTimezone?: string,
): string {
  if (Number.isFinite(latitude) && Number.isFinite(longitude)) {
    try {
      const lookedUp = tzlookup(latitude, longitude);
      if (lookedUp && timezoneFormatterCheck(lookedUp)) {
        return lookedUp;
      }
    } catch {
      // Fall through to validated fallback
    }
  }
  if (fallbackTimezone && timezoneFormatterCheck(fallbackTimezone)) {
    return fallbackTimezone;
  }
  return detectBrowserTimezone();
}

export async function requestCurrentLocation(): Promise<LocationConfig> {
  if (typeof navigator === 'undefined' || !navigator.geolocation) {
    throw new Error("PrayFirst couldn't determine your location. Choose your location manually.");
  }

  return new Promise((resolve, reject) => {
    navigator.geolocation.getCurrentPosition(
      (position) => {
        const latitude = Number(position.coords.latitude.toFixed(4));
        const longitude = Number(position.coords.longitude.toFixed(4));
        const timezone = resolveTimezoneForCoordinates(latitude, longitude, detectBrowserTimezone());
        resolve({
          mode: 'auto',
          label: `Current location (${latitude.toFixed(2)}, ${longitude.toFixed(2)})`,
          latitude,
          longitude,
          timezone,
        });
      },
      () => {
        reject(new Error("PrayFirst couldn't determine your location. Choose your location manually."));
      },
      { enableHighAccuracy: false, timeout: 10000, maximumAge: 300000 },
    );
  });
}
