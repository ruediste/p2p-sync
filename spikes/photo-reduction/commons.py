"""Access to the API of Wikimedia Commons: one request at a time, and waiting when asked to."""
import json
import time
import urllib.error
import urllib.parse
import urllib.request

HEADERS = {'User-Agent': 'photo-reduction-spike/1.0 (research script; python-urllib)'}


def fetch(url, timeout=60):
    for attempt in range(8):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=HEADERS), timeout=timeout) as response:
                return response.read()
        except urllib.error.HTTPError as e:
            if e.code not in (429, 500, 502, 503, 504) or attempt == 7:
                raise
            time.sleep(int(e.headers.get('Retry-After') or 5 * 2 ** attempt) + 1)
        except (urllib.error.URLError, TimeoutError, ConnectionError):
            if attempt == 7:
                raise
            time.sleep(2 ** attempt)


def query(**parameters):
    parameters |= {'format': 'json', 'formatversion': 2, 'action': 'query'}
    return json.loads(fetch('https://commons.wikimedia.org/w/api.php?' + urllib.parse.urlencode(parameters)))
