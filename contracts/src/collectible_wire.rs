//! The shared metadata and Type arguments of native STEM collectibles.

pub const TITLE: u8 = 1;
pub const CONTENT: u8 = 2;
pub const SEED_SIZE: usize = 36;
pub const HASH_SIZE: usize = 32;
pub const ARGS_SIZE: usize = 5 + HASH_SIZE + SEED_SIZE;
pub const MAX_IMAGE_SIZE: usize = 32 * 1024;
pub const MAX_PROPERTY_SIZE: usize = 16 * (2 + 64 + 128);
const HEADER: usize = 27;
pub const MAX_STATE_SIZE: usize = HEADER + 96 + 2048 + 2 * 512 + MAX_PROPERTY_SIZE + MAX_IMAGE_SIZE;

pub fn arguments(role: u8, editor: &[u8; HASH_SIZE], seed: &[u8; SEED_SIZE]) -> [u8; ARGS_SIZE] {
    let mut out = [0; ARGS_SIZE];
    out[..4].copy_from_slice(b"STN1");
    out[4] = role;
    out[5..37].copy_from_slice(editor);
    out[37..].copy_from_slice(seed);
    out
}

pub fn identity(args: &[u8]) -> Option<(u8, &[u8; HASH_SIZE], &[u8; SEED_SIZE])> {
    let (role, rest) = args.strip_prefix(b"STN1")?.split_first()?;
    let (editor, seed) = rest.split_first_chunk()?;
    (matches!(*role, TITLE | CONTENT) && *editor != [0; HASH_SIZE]).then_some((*role, editor, seed.try_into().ok()?))
}

pub fn property(raw: &[u8]) -> Option<(&str, &str, &[u8])> {
    let (sizes, tail) = raw.split_first_chunk::<2>()?;
    let (name, tail) = tail.split_at_checked(sizes[0].into())?;
    let (value, tail) = tail.split_at_checked(sizes[1].into())?;
    Some((core::str::from_utf8(name).ok()?, core::str::from_utf8(value).ok()?, tail))
}

fn text(raw: &str, max: usize, multiline: bool) -> bool {
    raw.len() <= max
        && !raw.chars().any(|c| {
            (c.is_control() && !(multiline && matches!(c, '\n' | '\t')))
                || matches!(c, '\u{061c}' | '\u{200e}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
        })
}

fn url(raw: &str) -> bool {
    raw.is_empty()
        || (raw.len() <= 512
            && raw.bytes().all(|b| b.is_ascii_graphic())
            && raw.strip_prefix("https://").or_else(|| raw.strip_prefix("ipfs://")).is_some_and(|rest| !rest.is_empty()))
}

fn webp(bytes: &[u8]) -> bool {
    bytes.is_empty()
        || (bytes.len() >= 16
            && bytes.len() <= MAX_IMAGE_SIZE
            && bytes.starts_with(b"RIFF")
            && &bytes[8..12] == b"WEBP"
            && u32::from_le_bytes(bytes[4..8].try_into().unwrap_or_default()) as usize == bytes.len() - 8)
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Metadata<'a> {
    pub name: &'a str,
    pub description: &'a str,
    pub artwork_link: &'a str,
    pub related_link: &'a str,
    pub properties: &'a [u8],
    pub image: &'a [u8],
}

impl Metadata<'_> {
    fn valid(&self) -> bool {
        if self.name.is_empty()
            || self.name.trim() != self.name
            || !text(self.name, 96, false)
            || !text(self.description, 2048, true)
            || !url(self.artwork_link)
            || !url(self.related_link)
            || !webp(self.image)
            || self.properties.len() > MAX_PROPERTY_SIZE
        {
            return false;
        }
        let mut names = [""; 16];
        let mut count = 0;
        let mut rest = self.properties;
        while !rest.is_empty() {
            let Some((name, value, tail)) = property(rest) else {
                return false;
            };
            if count == names.len()
                || name.is_empty()
                || name.trim() != name
                || !text(name, 64, false)
                || !text(value, 128, false)
                || names[..count].iter().any(|previous| previous.eq_ignore_ascii_case(name))
            {
                return false;
            }
            names[count] = name;
            count += 1;
            rest = tail;
        }
        true
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct State<'a> {
    pub revision: u64,
    pub editable: bool,
    pub retired: bool,
    pub metadata: Metadata<'a>,
}

impl<'a> State<'a> {
    pub fn decode(raw: &'a [u8]) -> Option<Self> {
        if !(HEADER..=MAX_STATE_SIZE).contains(&raw.len()) || !raw.starts_with(b"SCM1") || raw[4] > 3 {
            return None;
        }
        let mut data = &raw[HEADER..];
        let mut field = |index| {
            let length = u16::from_le_bytes(raw.get(index..index + 2)?.try_into().ok()?);
            let (head, tail) = data.split_at_checked(length.into())?;
            data = tail;
            Some(head)
        };
        let name = core::str::from_utf8(field(13)?).ok()?;
        let description = core::str::from_utf8(field(15)?).ok()?;
        let artwork_link = core::str::from_utf8(field(17)?).ok()?;
        let related_link = core::str::from_utf8(field(19)?).ok()?;
        let properties = field(21)?;
        let image_size = u32::from_le_bytes(raw[23..27].try_into().ok()?) as usize;
        if data.len() != image_size {
            return None;
        }
        let metadata = Metadata { name, description, artwork_link, related_link, properties, image: data };
        let revision = u64::from_le_bytes(raw[5..13].try_into().ok()?);
        let editable = raw[4] & 1 != 0;
        let retired = raw[4] & 2 != 0;
        (metadata.valid() && (editable || revision == 0)).then_some(Self { revision, editable, retired, metadata })
    }

    pub fn encode(&self, raw: &mut [u8]) -> Option<usize> {
        if raw.len() < HEADER || !self.metadata.valid() || (!self.editable && self.revision != 0) {
            return None;
        }
        raw[..4].copy_from_slice(b"SCM1");
        raw[4] = u8::from(self.editable) | (u8::from(self.retired) << 1);
        raw[5..13].copy_from_slice(&self.revision.to_le_bytes());
        let data = self.metadata;
        let mut end = HEADER;
        for (index, field) in [
            data.name.as_bytes(),
            data.description.as_bytes(),
            data.artwork_link.as_bytes(),
            data.related_link.as_bytes(),
            data.properties,
        ]
        .into_iter()
        .enumerate()
        {
            let offset = 13 + index * 2;
            raw[offset..offset + 2].copy_from_slice(&(field.len() as u16).to_le_bytes());
            raw.get_mut(end..end + field.len())?.copy_from_slice(field);
            end += field.len();
        }
        raw[23..27].copy_from_slice(&(data.image.len() as u32).to_le_bytes());
        raw.get_mut(end..end + data.image.len())?.copy_from_slice(data.image);
        Some(end + data.image.len())
    }
}
