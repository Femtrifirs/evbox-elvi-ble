"""Direkter Zugriff auf BlueZ über D-Bus: Adapter auflisten, Kopplung automatisch
beantworten, alte (klassische) Kopplungen entfernen.

Nur Linux. Nutzt dbus_fast, das mit bleak installiert wird.
"""
import re

AGENT_PATH = "/de/elvi/agent"
BLUEZ = "org.bluez"


async def _bus():
    from dbus_fast import BusType
    from dbus_fast.aio import MessageBus

    return await MessageBus(bus_type=BusType.SYSTEM).connect()


async def _call(bus, path, interface, member, signature="", body=()):
    from dbus_fast import Message, MessageType

    reply = await bus.call(Message(destination=BLUEZ, path=path, interface=interface,
                                   member=member, signature=signature, body=list(body)))
    if reply.message_type == MessageType.ERROR:
        raise RuntimeError(f"{reply.error_name}: {reply.body[0] if reply.body else ''}")
    return reply.body


async def list_adapters():
    """[{name: 'hci0', path, address, alias, powered, le}] sortiert nach Name."""
    bus = await _bus()
    try:
        objects = (await _call(bus, "/", "org.freedesktop.DBus.ObjectManager",
                               "GetManagedObjects"))[0]
    finally:
        bus.disconnect()
    return parse_adapters(objects)


def parse_adapters(objects):
    out = []
    for path, ifaces in objects.items():
        props = ifaces.get("org.bluez.Adapter1")
        if props is None:
            continue

        def get(key, default=None):
            return props[key].value if key in props else default

        roles = get("Roles", []) or []
        out.append({"name": path.rsplit("/", 1)[-1], "path": path,
                    "address": get("Address", "?"), "alias": get("Alias", ""),
                    "powered": bool(get("Powered", False)),
                    "le": "central" in roles or not roles})
    return sorted(out, key=lambda a: a["name"])


async def remove_device(adapter, address):
    """Gerät samt Kopplung aus BlueZ entfernen. True, wenn es bekannt war."""
    bus = await _bus()
    try:
        objects = (await _call(bus, "/", "org.freedesktop.DBus.ObjectManager",
                               "GetManagedObjects"))[0]
        removed = False
        for path, ifaces in objects.items():
            dev = ifaces.get("org.bluez.Device1")
            if not dev or dev["Address"].value.upper() != address.upper():
                continue
            adapter_path = path.rsplit("/", 1)[0]
            if adapter and not adapter_path.endswith("/" + adapter):
                continue
            await _call(bus, adapter_path, "org.bluez.Adapter1", "RemoveDevice", "o", [path])
            removed = True
        return removed
    finally:
        bus.disconnect()


async def prefer_le(path):
    """Device1.PreferredBearer = "le" setzen (BlueZ ab 5.80, teils nur mit
    Experimental = true). Gibt None bei Erfolg, sonst den Fehlertext zurück."""
    from dbus_fast import Variant

    bus = await _bus()
    try:
        await _call(bus, path, "org.freedesktop.DBus.Properties", "Set", "ssv",
                    ["org.bluez.Device1", "PreferredBearer", Variant("s", "le")])
        return None
    except RuntimeError as e:
        return str(e)
    finally:
        bus.disconnect()


class PairingAgent:
    """Beantwortet Kopplungsanfragen der gewählten Box automatisch, alle anderen nicht.

    get_address() und get_code() liefern die aktuelle Box und Kennung,
    log(text, level) meldet, was passiert ist.
    """

    def __init__(self, get_address, get_code, log):
        self.get_address = get_address
        self.get_code = get_code
        self.log = log
        self.bus = None

    async def start(self):
        from dbus_fast import DBusError
        from dbus_fast.service import ServiceInterface, method

        agent = self

        def check(device):
            address = (agent.get_address() or "").upper()
            if not address or not device.upper().endswith(address.replace(":", "_")):
                agent.log(f"Kopplungsanfrage von fremdem Gerät abgelehnt ({device})", "warn")
                raise DBusError("org.bluez.Error.Rejected", "nicht die gewählte Box")

        def code():
            value = (agent.get_code() or "").strip()
            if not value:
                agent.log("Box will koppeln, Kennung fehlt (Taste c)", "error")
                raise DBusError("org.bluez.Error.Rejected", "keine Kennung")
            return value

        class Agent(ServiceInterface):
            def __init__(self):
                super().__init__("org.bluez.Agent1")

            @method()
            def Release(self):
                pass

            @method()
            def RequestPinCode(self, device: "o") -> "s":
                check(device)
                agent.log("Kopplung: PIN automatisch gesendet", "ok")
                return code()

            @method()
            def RequestPasskey(self, device: "o") -> "u":
                check(device)
                value = code()
                if not re.fullmatch(r"\d{1,6}", value):
                    agent.log("Box verlangt 6-stelligen Passkey, Kennung passt nicht", "error")
                    raise DBusError("org.bluez.Error.Rejected", "Kennung kein Passkey")
                agent.log("Kopplung: Passkey automatisch gesendet", "ok")
                return int(value)

            @method()
            def DisplayPinCode(self, device: "o", pincode: "s"):
                check(device)
                agent.log(f"Kopplung: Box zeigt PIN {pincode}")

            @method()
            def DisplayPasskey(self, device: "o", passkey: "u", entered: "q"):
                agent.log(f"Kopplung: Passkey {passkey:06d}")

            @method()
            def RequestConfirmation(self, device: "o", passkey: "u"):
                check(device)
                agent.log(f"Kopplung: Bestätigung {passkey:06d} automatisch angenommen", "ok")

            @method()
            def RequestAuthorization(self, device: "o"):
                check(device)
                agent.log("Kopplung: automatisch erlaubt", "ok")

            @method()
            def AuthorizeService(self, device: "o", uuid: "s"):
                check(device)

            @method()
            def Cancel(self):
                agent.log("Kopplung von der Gegenseite abgebrochen", "warn")

        self.bus = await _bus()
        self.bus.export(AGENT_PATH, Agent())
        await _call(self.bus, "/org/bluez", "org.bluez.AgentManager1", "RegisterAgent",
                    "os", [AGENT_PATH, "KeyboardDisplay"])
        # Standard-Agent: auch Anfragen, die von der Box ausgehen, landen hier
        await _call(self.bus, "/org/bluez", "org.bluez.AgentManager1", "RequestDefaultAgent",
                    "o", [AGENT_PATH])

    async def stop(self):
        if self.bus is None:
            return
        try:
            await _call(self.bus, "/org/bluez", "org.bluez.AgentManager1", "UnregisterAgent",
                        "o", [AGENT_PATH])
        except Exception:
            pass
        self.bus.disconnect()
        self.bus = None
