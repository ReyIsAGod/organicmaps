package app.organicmaps.intent;

import java.io.IOException;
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
    for (int i = 0; i < MAX_REDIRECTS && isShort(url); ++i)
    {
      final URL source = new URL(url.replaceFirst("(?i)^http:", "https:"));
      final HttpURLConnection connection = (HttpURLConnection) source.openConnection();
      try
      {
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        final String location = connection.getHeaderField("Location");
        if (location == null)
          break;
        url = new URL(source, location).toString();
      }
      finally
      {
        connection.disconnect();
      }
    }
    return url;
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
