-- Conservative HTML email cleanup run before tables.lua:
-- removes hidden preheader blocks, 1x1 tracking pixels, empty-alt images,
-- empty/dummy links, invisible filler characters, and empty wrapper blocks,
-- while keeping visible text, alt text, and real links intact.

local INVISIBLE = {
  "\u{200B}", -- zero-width space
  "\u{200C}", -- zero-width non-joiner (&zwnj;)
  "\u{034F}", -- combining grapheme joiner (&#847;)
  "\u{FEFF}", -- zero-width no-break space / BOM
  "\u{00AD}", -- soft hyphen
  "\u{2060}", -- word joiner
  "\u{2007}", -- figure space (&#8199;, common email preheader filler)
}

local NBSP = "\u{00A0}"
local NBSP_PAIR = NBSP .. NBSP

local function is_hidden(attr)
  local style = attr and attr.attributes and attr.attributes["style"]
  if not style then return false end
  local lower = style:lower():gsub("%s+", "")
  if lower:find("display:none", 1, true) then return true end
  if lower:find("visibility:hidden", 1, true) then return true end
  if lower:find("max-height:0", 1, true) and lower:find("opacity:0", 1, true) then return true end
  return false
end

local function is_tiny_dimension(val)
  if not val then return false end
  local n = tonumber(val:match("^%s*(%d+)%s*[pP]?[xX]?%s*$"))
  return n ~= nil and n <= 1
end

local function is_blank_inlines(inlines)
  for _, item in ipairs(inlines) do
    local t = item.t
    if t ~= "Space" and t ~= "SoftBreak" and t ~= "LineBreak" then
      if t == "Str" then
        if not item.text:match("^%s*$") then return false end
      else
        return false
      end
    end
  end
  return true
end

function Str(el)
  local s = el.text
  for _, ch in ipairs(INVISIBLE) do
    if s:find(ch, 1, true) then
      s = s:gsub(ch, "")
    end
  end
  -- Collapse runs of two or more NBSP spacers into a single regular space.
  while s:find(NBSP_PAIR, 1, true) do
    s = s:gsub(NBSP_PAIR, NBSP)
  end
  if s == NBSP then
    return pandoc.Space()
  end
  if s == "" then
    return {}
  end
  if s ~= el.text then
    el.text = s
  end
  return el
end

function Image(el)
  local attrs = el.attr and el.attr.attributes or {}
  if is_tiny_dimension(attrs["width"]) or is_tiny_dimension(attrs["height"]) then
    return {}
  end
  if is_blank_inlines(el.caption) then
    return {}
  end
  return el.caption
end

function Link(el)
  if is_blank_inlines(el.content) then
    return {}
  end
  local target = el.target or ""
  if target == "" or target:sub(1, 1) == "#" or target:lower():match("^%s*javascript:") then
    return el.content
  end
  el.attr = pandoc.Attr()
  return el
end

function Span(el)
  if is_hidden(el.attr) then return {} end
  return el.content
end

function Div(el)
  if is_hidden(el.attr) then return {} end
  return el.content
end

function Plain(el)
  if is_blank_inlines(el.content) then return {} end
  return el
end

function Para(el)
  if is_blank_inlines(el.content) then return {} end
  return el
end
