package app.organicmaps.intent;

import app.organicmaps.sdk.util.log.Logger;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Translates Google Maps links into geo: URIs, which the core already understands. */
final class GoogleMapsLink
{
  private static final String TAG = GoogleMapsLink.class.getSimpleName();
  private static final String NUMBER = "([+-]?\\d+(?:\\.\\d+)?)";
  private static final Pattern URL_PARTS =
      Pattern.compile("^https?://([^/?#:]+)(?::\\d+)?([^?#]*)(?:\\?([^#]*))?(?:#.*)?$", Pattern.CASE_INSENSITIVE);
  private static final Pattern URL_IN_TEXT = Pattern.compile("https?://\\S+");
  private static final Pattern GOOGLE_HOST =
      Pattern.compile("(?:www\\.|maps\\.|consent\\.)?google\\.[a-z]{2,3}(?:\\.[a-z]{2})?");
  private static final Pattern PIN = Pattern.compile("!3d" + NUMBER + "!4d" + NUMBER);
  private static final Pattern VIEWPORT = Pattern.compile("@" + NUMBER + "," + NUMBER + "(?:,(\\d+(?:\\.\\d+)?)z)?");
  private static final Pattern COORDINATES =
      Pattern.compile("(?:loc:)?\\s*" + NUMBER + "\\s*,\\s*" + NUMBER + "\\s*(?:\\(.*\\))?");
  // [distance, lon, lat] of the place record in a Maps embed page. Decimal
  // points are required so placeholder arrays such as [0,0,0] do not match.
  private static final Pattern EMBED_COORDS =
      Pattern.compile("\\[\\d+\\.\\d+,(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)\\]");
  private static final int MAX_REDIRECTS = 5;
  private static final int TIMEOUT_MS = 10000;

  private GoogleMapsLink() {}

  /** @return the first Google Maps link in the text, or null. */
  static String find(String text)
  {
    if (text == null)
      return null;
    final Matcher m = URL_IN_TEXT.matcher(text);
    while (m.find())
      if (isShort(m.group()) || isLong(m.group()))
        return m.group();
    return null;
  }

  static boolean isShort(String url)
  {
    final Matcher m = URL_PARTS.matcher(url);
    if (!m.matches())
      return false;
    final String host = m.group(1).toLowerCase(Locale.ROOT);
    return host.equals("maps.app.goo.gl") || (host.equals("goo.gl") && m.group(2).startsWith("/maps"));
  }

  private static boolean isLong(String url)
  {
    final Matcher m = URL_PARTS.matcher(url);
    if (!m.matches())
      return false;
    final String host = m.group(1).toLowerCase(Locale.ROOT);
    if (!GOOGLE_HOST.matcher(host).matches())
      return false;
    final String path = m.group(2);
    return host.startsWith("maps.") || host.startsWith("consent.") || path.equals("/maps") || path.startsWith("/maps/");
  }

  /** Follows redirects of a short link. Does network I/O, so never call it on the UI thread. */
  static String expand(String url) throws IOException
  {
    // Follow redirects from both short links and intermediate Google Maps URLs.
    url = followRedirects(url);

    // Some shared links resolve to a maps.google.com URL containing an FTID
    // but no coordinates. Resolve its CID to obtain the canonical place URL.
    if (!PIN.matcher(url).find())
    {
      final String cid = extractCid(url);
      if (cid != null)
      {
        final String cidUrl = "https://www.google.com/maps?cid=" + cid;
        final String resolved = followRedirects(cidUrl);

        if (PIN.matcher(resolved).find())
          url = resolved;
      }
    }

    // The ?cid= page is now served as a 200 app shell with no redirect and
    // no place data. Fall back to the embed endpoint, which renders the
    // place record server-side.
    if (!PIN.matcher(url).find())
    {
      final String resolved = resolveByEmbed(url);
      if (resolved != null)
        url = resolved;
    }

    return url;
  }

  /** Follow HTTP redirects across Google Maps URLs. */
  private static String followRedirects(String url) throws IOException
  {
    for (int i = 0; i < MAX_REDIRECTS; ++i)
    {
      if (!isShort(url) && !isLong(url))
        break;

      final URL source = new URL(url.replaceFirst("(?i)^http:", "https:"));
      final HttpURLConnection connection =
          (HttpURLConnection) source.openConnection();

      try
      {
        connection.setRequestMethod("GET");
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestProperty("User-Agent",
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
                + "Chrome/120.0 Mobile Safari/537.36");

        final int status = connection.getResponseCode();
        final String location = connection.getHeaderField("Location");

        if (status < 300 || status >= 400 || location == null)
        {
          Logger.i(TAG, "Google Maps: no redirect, status=" + status + " url=" + url);
          break;
        }

        final String next = new URL(source, location).toString();

        if (!isShort(next) && !isLong(next))
          break;

        url = next;
      }
      finally
      {
        connection.disconnect();
      }
    }

    return url;
  }

  /** Extract the decimal CID from Google's hexadecimal FTID. */
  private static String extractCid(String url)
  {
    final Matcher parts = URL_PARTS.matcher(url);
    if (!parts.matches())
      return null;

    final Map<String, String> params = parseQuery(parts.group(3));
    final String ftid = params.get("ftid");
    if (ftid == null)
      return null;

    final Matcher matcher =
        Pattern.compile("0x[0-9a-fA-F]+:0x([0-9a-fA-F]+)")
            .matcher(ftid);

    if (!matcher.find())
      return null;

    try
    {
      return Long.toUnsignedString(
          Long.parseUnsignedLong(matcher.group(1), 16));
    }
    catch (NumberFormatException e)
    {
      return null;
    }
  }

  /**
   * Resolve the place of a URL that only has a search query (and FTID) via
   * the Maps embed endpoint, whose page contains the place record with its
   * coordinates. @return a canonical place URL with a PIN, or null.
   */
  private static String resolveByEmbed(String url)
  {
    final Matcher parts = URL_PARTS.matcher(url);
    if (!parts.matches())
      return null;

    final Map<String, String> params = parseQuery(parts.group(3));
    final String query = params.get("q");
    final String ftid = params.get("ftid");
    if (query == null || query.isEmpty())
      return null;

    final String body;
    try
    {
      final URL source = new URL(
          "https://www.google.com/maps?q=" + URLEncoder.encode(query, "UTF-8") + "&output=embed");
      final HttpURLConnection connection = (HttpURLConnection) source.openConnection();
      try
      {
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        connection.setRequestProperty("User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = connection.getInputStream())
        {
          final byte[] buffer = new byte[4096];
          int read;
          while ((read = in.read(buffer)) != -1)
            out.write(buffer, 0, read);
        }
        body = out.toString("UTF-8");
      }
      finally
      {
        connection.disconnect();
      }
    }
    catch (IOException e)
    {
      Logger.w(TAG, "Google Maps embed lookup failed", e);
      return null;
    }

    // The coordinates precede the record's FTID; the last match before it
    // belongs to this place. Without an FTID, take the last match overall.
    final int ftidIndex = ftid == null ? -1 : body.indexOf('"' + ftid + '"');
    final String head = ftidIndex >= 0 ? body.substring(0, ftidIndex) : body;
    final Matcher coords = EMBED_COORDS.matcher(head);
    String point = null;
    while (coords.find())
    {
      final String candidate =
          point(formatCoordinate(coords.group(2)), formatCoordinate(coords.group(1)));
      if (candidate != null)
        point = candidate;
    }
    if (point == null)
      return null;

    final String[] latLon = point.split(",");
    return "https://www.google.com/maps/place/" + encode(query)
        + "/@" + point + "/data=!3m1!4b1!4m6!3m5!8m2!3d" + latLon[0] + "!4d" + latLon[1];
  }

  /** Trim a coordinate to 7 decimal places (~1 cm), as in Google place URLs. */
  private static String formatCoordinate(String value)
  {
    String s = String.format(Locale.ROOT, "%.7f", Double.parseDouble(value));
    while (s.contains(".") && s.endsWith("0"))
      s = s.substring(0, s.length() - 1);
    return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
  }

  /** @return a geo: URI, or null if the link has no usable place. */
  static String toGeoUri(String url)
  {
    final Matcher parts = URL_PARTS.matcher(url);
    if (!parts.matches() || !isLong(url))
      return null;

    final Map<String, String> params = parseQuery(parts.group(3));
    // EU users may be redirected to a cookie consent page which wraps the real link.
    if (parts.group(1).toLowerCase(Locale.ROOT).startsWith("consent."))
    {
      final String next = params.get("continue");
      return next == null ? null : toGeoUri(next);
    }

    final String[] path = parts.group(2).split("/");
    final boolean isDirections = path.length > 2 && path[2].equals("dir");
    String name = null;
    if (path.length > 3 && (path[2].equals("place") || path[2].equals("search")))
      name = decode(path[3]);
    else if (isDirections)
      for (int i = 3; i < path.length; ++i)
        if (!path[i].startsWith("@") && !path[i].startsWith("data="))
          name = decode(path[i]);

    // The exact pin of a place. The "@lat,lon" part is only the center of the screen.
    String pin = null;
    final Matcher pins = PIN.matcher(url);
    while (!isDirections && pins.find())
      pin = point(pins.group(1), pins.group(2));
    if (pin != null)
      return geo(pin, null, name);

    for (String key : new String[] {"q", "query", "destination", "daddr", "ll", "center"})
    {
      final String value = params.get(key);
      if (value == null || value.isEmpty() || value.startsWith("place_id:"))
        continue;
      final String point = parsePoint(value);
      if (point != null)
        return geo(point, null, null);
      if (name == null && !key.equals("ll") && !key.equals("center"))
        name = value;
    }
    if (name != null && parsePoint(name) != null)
      return geo(parsePoint(name), null, null);

    final Matcher view = VIEWPORT.matcher(url);
    final String center = view.find() ? point(view.group(1), view.group(2)) : null;
    if (name == null)
      return center == null ? null : geo(center, view.group(3), null);
    if (center != null && path.length > 2 && path[2].equals("place"))
      return geo(center, view.group(3), name);
    // Search by name, around the shown area if the link has one.
    final boolean nearby = center != null && !isDirections;
    return "geo:" + (nearby ? center : "0,0") + "?q=" + encode(name);
  }

  private static String geo(String point, String zoom, String label)
  {
    String uri = "geo:" + point;
    if (zoom != null)
      uri += "?z=" + zoom;
    if (label != null && parsePoint(label) == null)
      uri += "(" + encode(label) + ")";
    return uri;
  }

  private static String parsePoint(String value)
  {
    final Matcher m = COORDINATES.matcher(value);
    return m.matches() ? point(m.group(1), m.group(2)) : null;
  }

  private static String point(String lat, String lon)
  {
    if (Math.abs(Double.parseDouble(lat)) > 90 || Math.abs(Double.parseDouble(lon)) > 180)
      return null;
    return lat.replace("+", "") + "," + lon.replace("+", "");
  }

  private static Map<String, String> parseQuery(String query)
  {
    final Map<String, String> params = new HashMap<>();
    if (query == null)
      return params;
    for (String pair : query.split("&"))
    {
      final int eq = pair.indexOf('=');
      if (eq > 0)
        params.put(pair.substring(0, eq), decode(pair.substring(eq + 1)));
    }
    return params;
  }

  private static String decode(String s)
  {
    try
    {
      return URLDecoder.decode(s, "UTF-8");
    }
    catch (IllegalArgumentException | UnsupportedEncodingException e)
    {
      return s;
    }
  }

  private static String encode(String s)
  {
    try
    {
      return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }
    catch (UnsupportedEncodingException e)
    {
      throw new AssertionError(e);
    }
  }
}
