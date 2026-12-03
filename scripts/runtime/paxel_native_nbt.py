"""Independent strict native-item receipt reader; never rewrites game data."""
import base64
import gzip
import json
import struct
import zlib


def require(condition, message):
    """Receipt admission remains active under normal Python and python -O."""
    if not condition:
        raise ValueError(message)


class StrictNBT:
    def __init__(self, data):
        if len(data) > 8 * 1024 * 1024:
            raise ValueError('Native fixture NBT exceeds its bounded receipt size')
        self.data = data
        self.position = 0

    def take(self, size):
        if size < 0 or self.position + size > len(self.data):
            raise ValueError('Truncated native NBT')
        value = self.data[self.position:self.position + size]
        self.position += size
        return value

    def count(self):
        value = struct.unpack('>i', self.take(4))[0]
        if value < 0 or value > 100_000:
            raise ValueError('Invalid native NBT collection size')
        return value

    def string(self):
        # Preserve the exact encoded string bytes, including component content.
        return self.take(struct.unpack('>H', self.take(2))[0])

    def body(self, kind, depth=0):
        if depth > 128:
            raise ValueError('Native NBT nesting exceeds the fixture bound')
        if kind in (1, 2, 3, 4, 5, 6):
            return self.take({1: 1, 2: 2, 3: 4, 4: 8, 5: 4, 6: 8}[kind])
        if kind in (7, 11, 12):
            length = self.count()
            return length, self.take(length * {7: 1, 11: 4, 12: 8}[kind])
        if kind == 8:
            return self.string()
        if kind == 9:
            child = self.take(1)[0]
            length = self.count()
            if child > 12 or (child == 0 and length != 0):
                raise ValueError('Invalid native NBT list element type')
            return child, tuple(self.body(child, depth + 1) for _ in range(length))
        if kind == 10:
            fields = {}
            while (child := self.take(1)[0]) != 0:
                name = self.string()
                if name in fields:
                    raise ValueError('Duplicate native NBT compound key')
                fields[name] = child, self.body(child, depth + 1)
            # Only unordered compound-key serialization order is disregarded.
            return tuple(sorted(fields.items()))
        raise ValueError('Unknown native NBT tag type')

    def read(self):
        kind = self.take(1)[0]
        if kind != 10:
            raise ValueError('Native item must have a named compound root')
        result = kind, self.string(), self.body(kind)
        if self.position != len(self.data):
            raise ValueError('Trailing native NBT data')
        return result


def native_item(encoded):
    raw = base64.b64decode(encoded, validate=True)
    if not raw:
        return None
    if len(raw) > 4 * 1024 * 1024:
        raise ValueError('Compressed native fixture receipt is too large')
    inflater = zlib.decompressobj(16 + zlib.MAX_WBITS)
    data = inflater.decompress(raw, 8 * 1024 * 1024 + 1)
    if not inflater.eof or inflater.unused_data or inflater.unconsumed_tail:
        raise ValueError('Incomplete or trailing compressed native data')
    return StrictNBT(data).read()


def negative_controls():
    def text(value):
        value = value.encode()
        return struct.pack('>H', len(value)) + value

    def tag(kind, name, value):
        return bytes([kind]) + text(name) + value

    def root(fields):
        return b'\x0a\x00\x00' + b''.join(fields) + b'\x00'

    fields = [
        tag(3, 'count', struct.pack('>i', 37)),
        tag(3, 'typed_pdc', struct.pack('>i', 731)),
        tag(4, 'ledger', struct.pack('>q', 0x1020304050607080)),
        tag(7, 'bytes', struct.pack('>i', 3) + b'\x00\x01\xff'),
        tag(9, 'ordered', b'\x08' + struct.pack('>i', 2) + text('A') + text('B')),
        tag(8, 'hover', text('original')),
        tag(5, 'float', struct.pack('>f', 0.0)),
        tag(6, 'double', struct.pack('>d', 0.125)),
        tag(11, 'integers', struct.pack('>iii', 2, 731, -19)),
        tag(12, 'longs', struct.pack('>iqq', 2, 0x1020304050607080, -19)),
    ]
    expected = StrictNBT(root(fields)).read()
    require(expected == StrictNBT(root(list(reversed(fields)))).read(),
            'Compound-key reordering must retain the same complete typed tree')
    mutations = [
        (0, tag(3, 'count', struct.pack('>i', 36))),
        (1, tag(4, 'typed_pdc', struct.pack('>q', 731))),
        (2, tag(4, 'ledger', struct.pack('>q', 0x1020304050607081))),
        (3, tag(7, 'bytes', struct.pack('>i', 3) + b'\x00\x01\xfe')),
        (4, tag(9, 'ordered', b'\x08' + struct.pack('>i', 2) + text('B') + text('A'))),
        (5, tag(8, 'hover', text('changed'))),
        (6, tag(5, 'float', struct.pack('>f', -0.0))),
        (7, tag(6, 'double', struct.pack('>d', 0.25))),
        (8, tag(11, 'integers', struct.pack('>iii', 2, 731, -18))),
        (9, tag(12, 'longs', struct.pack('>iqq', 2, 0x1020304050607081, -19))),
    ]
    for index, replacement in mutations:
        changed = fields.copy()
        changed[index] = replacement
        require(expected != StrictNBT(root(changed)).read(), 'Typed native mutation was ignored')
    malformed = [root(fields + [fields[0]]), root(fields) + b'\x00', root(fields)[:-1],
                 root([tag(9, 'bad', b'\x03' + struct.pack('>i', -1))]),
                 root([tag(13, 'unknown', b'')])]
    for data in malformed:
        try:
            StrictNBT(data).read()
        except ValueError:
            pass
        else:
            raise ValueError('Malformed/duplicate/trailing native data was accepted')
    compressed = gzip.compress(root(fields), mtime=0)
    require(native_item(base64.b64encode(compressed).decode()) == expected,
            'Native compression changed the complete typed tree')
    for bad in (compressed + b'\x00', compressed + compressed):
        try:
            native_item(base64.b64encode(bad).decode())
        except ValueError:
            pass
        else:
            raise ValueError('Trailing compressed data was accepted')
    return {'typed_mutations_rejected': len(mutations), 'malformed_inputs_rejected': len(malformed) + 2}



def verify_paxel_receipts(folder):
    controls = negative_controls()
    def unique_fields(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError('Duplicate Paxel native receipt field')
            result[key] = value
        return result
    seed = json.loads((folder / 'paxel-registered-restart-fixtures.json').read_text(), object_pairs_hook=unique_fields)
    reload = json.loads((folder / 'paxel-registered-native-reload.json').read_text(), object_pairs_hook=unique_fields)
    require(type(seed) is list and type(reload) is list, 'Native receipts must be complete scenario lists')
    require(all(type(row) is dict and type(row.get('label')) is str for row in seed + reload),
            'Every native receipt must identify its scenario')
    modes = ('mine_shovel', 'mine_axe', 'mine_pickaxe', 'combat', 'cancelled_mine', 'cancelled_hit',
             'other_item_mine', 'other_item_hit', 'replaced_before_mine')
    expected = {f'{tier}-{amount}-{mode}' for tier in ('diamond', 'netherite') for amount in (1, 3) for mode in modes}
    first = {row['label']: row for row in seed}
    second = {row['label']: row for row in reload}
    require(len(seed) == len(reload) == len(expected) == 36 and set(first) == set(second) == expected,
            'Require every native scenario exactly once in seed and restart receipts')
    slots = reordered = 0
    identities = set()
    for label in sorted(expected):
        before = first[label]
        after = second[label]
        require(type(before['native_slots']) is int and type(after['native_slots']) is int
                and before['native_slots'] == after['native_slots'] == 43,
                f'{label}: require all 43 native player inventory slots')
        require(before['inventory_class'] == after['inventory_class'] == 'org.bukkit.craftbukkit.inventory.CraftInventoryPlayer',
                f'{label}: require the actual native PlayerInventory implementation')
        require(after['online'] is False, f'{label}: do not mislabel a detached fixture as a connected player')
        require(type(before['player_id']) is str and bool(before['player_id'])
                and before['player_id'] == after['player_id'] and before['player_id'] not in identities,
                f'{label}: require the same distinct saved player identity')
        identities.add(before['player_id'])
        group = label.rsplit('-', 1)[0]
        require(before['group'] == after['group'] == group, f'{label}: native scenario group differs')
        require(type(before['expected']) is list and type(before['after']) is list
                and type(after['before']) is list and type(after['after']) is list,
                f'{label}: native inventory receipts must be ordered slot lists')
        require(before['expected'] == before['after'] == after['before'],
                f'{label}: exact operation after-image and original raw receipt must match')
        require(len(after['before']) == len(after['after']) == 43, f'{label}: missing native inventory slots')
        for slot, (old, new) in enumerate(zip(after['before'], after['after'])):
            require(type(old) is str and type(new) is str, f'{label} slot{slot}: native item receipt is not encoded text')
            require(native_item(old) == native_item(new), f'{label} slot{slot}: full typed native payload changed')
            reordered += old != new
            slots += 1
    return {**controls, 'scenarios': 36, 'native_inventory_slots_verified': slots,
            'compound_order_only_changes': reordered, 'scope': 'Detached native CraftPlayer/43-slot PlayerInventory and real PlayerDataStorage, separate JVM; no connected-client claim'}
