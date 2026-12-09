import argparse
import json
import socket
import sys
import time


MAX_REQUEST = 128 * 1024
MAX_RESPONSE = 8 * 1024 * 1024
TIMEOUT = 15


def exchange(name, request, timeout=TIMEOUT):
    wire = (json.dumps(request, allow_nan=False) + "\n").encode("utf-8")
    if len(wire) > MAX_REQUEST:
        raise ValueError("Request exceeds the Android control size limit.")

    deadline = time.monotonic() + timeout
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as connection:
        connection.settimeout(timeout)
        connection.connect("\0" + name)
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError
        connection.settimeout(remaining)
        connection.sendall(wire)
        response = bytearray()
        while len(response) < MAX_RESPONSE:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError
            connection.settimeout(remaining)
            chunk = connection.recv(min(65536, MAX_RESPONSE - len(response)))
            if not chunk:
                raise ValueError("Android control closed without a complete response.")
            data, newline, _ = chunk.partition(b"\n")
            response.extend(data)
            if newline:
                return response.decode("utf-8")
    raise ValueError("Response exceeds the Android control size limit.")


def result_data(raw, command):
    envelope = json.loads(raw)
    if not isinstance(envelope, dict):
        raise ValueError
    if isinstance(envelope.get("error"), str):
        return None, envelope["error"] or "Android control failed."

    result = envelope["result"]
    items = result["contentItems"]
    text = items[0]["text"]
    if items[0]["type"] != "inputText" or not isinstance(text, str):
        raise ValueError
    if result["success"] is False:
        return None, text or "Android control failed."
    if result["success"] is not True:
        raise ValueError
    data = json.loads(text)
    if not isinstance(data, dict) or (command == "action" and not isinstance(data.get("accepted"), bool)):
        raise ValueError
    if len(items) == 2:
        image = items[1]
        if command != "screen" or image["type"] != "inputImage" or not isinstance(image["imageUrl"], str):
            raise ValueError
        data["imageUrl"] = image["imageUrl"]
    elif len(items) != 1:
        raise ValueError
    return data, None


def read_result(socket_name, session, command, arguments, timeout=TIMEOUT):
    request = {"session": session, "command": command, "arguments": arguments}
    raw = exchange(socket_name, request, timeout)
    try:
        return result_data(raw, command)
    except (ValueError, TypeError, KeyError, IndexError, RecursionError) as error:
        raise ValueError("Invalid response from Android control.") from error


def wait_for_screen(socket_name, session, options):
    package = options.get("package")
    timeout_ms = options.get("timeoutMs", 10000)
    selectors = {field: options[field] for field in ("viewId", "text") if field in options}
    if (options.keys() - {"package", "viewId", "text", "enabled", "timeoutMs"}
            or not isinstance(package, str) or not package.strip()
            or type(timeout_ms) is not int or not 1 <= timeout_ms <= 30000
            or any(not isinstance(value, str) or not value for value in selectors.values())
            or ("enabled" in options and (type(options["enabled"]) is not bool or not selectors))):
        raise ValueError("Expected an app package, optional viewId or text, and a timeoutMs of 1–30000. "
                         "The enabled filter requires a selector and a boolean.")

    probe = {field: value for field, value in options.items() if field != "timeoutMs"}
    deadline = time.monotonic() + timeout_ms / 1000
    while (remaining := deadline - time.monotonic()) > 0:
        data, error = read_result(socket_name, session, "wait-screen", probe, min(TIMEOUT, remaining))
        if error is not None:
            return None, error
        if data.get("status") != "waiting":
            if data.get("package") != package or not isinstance(data.get("nodes"), list) or not data.get("snapshotId"):
                raise ValueError("Invalid screen response from Android control.")
            return data, None
        time.sleep(max(0, min(0.2, deadline - time.monotonic())))
    return None, "Waiting for the requested Android screen timed out."


class Arguments(argparse.ArgumentParser):
    def error(self, message):
        super().error("Expected --socket NAME --session TOKEN {status,apps,screen,wait-screen,action,now-playing} [JSON_ARGUMENTS].")


def main():
    parser = Arguments(prog="androidctl", allow_abbrev=False,
                       description="Operate Android during the current authorized Codex turn.")
    parser.add_argument("--socket", required=True)
    parser.add_argument("--session", required=True)
    parser.add_argument("command", choices=("status", "apps", "screen", "wait-screen", "action", "now-playing"))
    parser.add_argument("arguments", nargs="?", default="{}")
    args = parser.parse_args()
    if not args.socket or "\0" in args.socket or len(args.socket.encode("utf-8", "surrogateescape")) > 107:
        parser.exit(2, "androidctl: Invalid socket name.\n")
    if not args.session:
        parser.exit(2, "androidctl: Missing session token.\n")

    try:
        arguments = json.loads(args.arguments)
        if not isinstance(arguments, dict):
            raise ValueError
        json.dumps(arguments, allow_nan=False)
    except (ValueError, RecursionError):
        parser.exit(2, "androidctl: Expected a JSON object.\n")
    if args.command == "screen":
        arguments.setdefault("screenshot", False)

    try:
        if args.command == "wait-screen":
            data, error = wait_for_screen(args.socket, args.session, arguments)
        else:
            data, error = read_result(args.socket, args.session, args.command, arguments)
    except TimeoutError:
        message = "Waiting for the requested Android screen timed out." if args.command == "wait-screen" else (
            "Android control timed out. Inspect the screen before retrying an action.")
        print(message, file=sys.stderr)
        return 1
    except OSError:
        print("Could not connect to Android control for this turn.", file=sys.stderr)
        return 1
    except ValueError as exc:
        print(str(exc).replace(args.session, "[redacted]"), file=sys.stderr)
        return 1

    try:
        if error is None:
            encoded = json.dumps(data, allow_nan=False)
            if json.dumps(args.session)[1:-1] in encoded:
                raise ValueError
            print(encoded)
            return int(args.command == "action" and not data["accepted"])
        print(json.dumps({"error": error.replace(args.session, "[redacted]")}), file=sys.stderr)
    except (ValueError, TypeError, KeyError, IndexError, RecursionError):
        print("Invalid response from Android control.", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
