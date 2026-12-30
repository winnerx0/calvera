import { useEffect, useMemo, useRef, useState } from "react"
import { ArrowUp, Loader2, Plus, Search, X } from "lucide-react"
import ReactMarkdown from "react-markdown"
import { api } from "@/lib/api"
import type { PrReview } from "@/lib/types"
import { Button } from "@/components/ui/button"
import { Input } from "@/components/ui/input"
import { Skeleton } from "@/components/ui/skeleton"
import { StatusBadge } from "@/components/StatusBadge"
import { cn } from "@/lib/utils"

type Message = { role: "user" | "assistant"; content: string }
const emptyThread: Message[] = []

export default function Chat() {
  const [reviews, setReviews] = useState<PrReview[] | null>(null)
  const [reviewsError, setReviewsError] = useState<string | null>(null)
  const [selectedId, setSelectedId] = useState<number | null>(null)
  const [threads, setThreads] = useState<Record<number, Message[]>>({})
  const [question, setQuestion] = useState("")
  const [streaming, setStreaming] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [historyError, setHistoryError] = useState<{ reviewId: number; message: string } | null>(null)
  const [historyAttempt, setHistoryAttempt] = useState(0)
  const [pickerOpen, setPickerOpen] = useState(false)
  const [search, setSearch] = useState("")
  const abortRef = useRef<AbortController | null>(null)
  const scrollRef = useRef<HTMLDivElement | null>(null)
  const pickerRef = useRef<HTMLDivElement | null>(null)
  const searchRef = useRef<HTMLInputElement | null>(null)

  useEffect(() => {
    api
      .get<PrReview[]>("/api/reviews")
      .then(setReviews)
      .catch((e: Error) => setReviewsError(e.message))
  }, [])

  useEffect(() => () => abortRef.current?.abort(), [])

  useEffect(() => {
    if (!pickerOpen) return
    const onDown = (e: MouseEvent) => {
      if (!pickerRef.current?.contains(e.target as Node)) setPickerOpen(false)
    }
    const onKey = (e: KeyboardEvent) => e.key === "Escape" && setPickerOpen(false)
    document.addEventListener("mousedown", onDown)
    document.addEventListener("keydown", onKey)
    queueMicrotask(() => searchRef.current?.focus())
    return () => {
      document.removeEventListener("mousedown", onDown)
      document.removeEventListener("keydown", onKey)
    }
  }, [pickerOpen])

  const selected = useMemo(
    () => reviews?.find((r) => r.id === selectedId) ?? null,
    [reviews, selectedId]
  )
  const savedThread = selectedId == null ? undefined : threads[selectedId]
  const thread = savedThread ?? emptyThread
  const historyLoaded = savedThread != null
  const currentHistoryError = historyError?.reviewId === selectedId ? historyError?.message : null

  useEffect(() => {
    if (selectedId == null || historyLoaded) return
    const controller = new AbortController()
    api.get<Message[]>(`/api/reviews/${selectedId}/messages`, controller.signal)
      .then((messages) => {
        if (!controller.signal.aborted) {
          setThreads((prev) => ({ ...prev, [selectedId]: messages }))
          setHistoryError(null)
        }
      })
      .catch((e: Error) => {
        if (!controller.signal.aborted) setHistoryError({ reviewId: selectedId, message: e.message })
      })
    return () => controller.abort()
  }, [selectedId, historyLoaded, historyAttempt])

  useEffect(() => {
    scrollRef.current?.scrollTo({ top: scrollRef.current.scrollHeight })
  }, [thread, streaming])

  const filteredReviews = useMemo(() => {
    if (!reviews) return null
    const q = search.trim().toLowerCase()
    if (!q) return reviews
    return reviews.filter(
      (r) =>
        r.repositoryFullName.toLowerCase().includes(q) ||
        (r.prTitle ?? "").toLowerCase().includes(q) ||
        String(r.prNumber).includes(q)
    )
  }, [reviews, search])

  const pickReview = (id: number) => {
    setSelectedId(id)
    setPickerOpen(false)
    setSearch("")
    setError(null)
  }

  const append = (id: number, fn: (m: Message[]) => Message[]) =>
    setThreads((prev) => ({ ...prev, [id]: fn(prev[id] ?? []) }))

  const send = async (e: React.FormEvent) => {
    e.preventDefault()
    if (selectedId == null || !historyLoaded || !question.trim() || abortRef.current) return
    const id = selectedId
    const q = question.trim()
    setQuestion("")
    setError(null)
    append(id, (msgs) => [
      ...msgs,
      { role: "user", content: q },
      { role: "assistant", content: "" },
    ])
    setStreaming(true)

    const controller = new AbortController()
    abortRef.current = controller

    let reader: ReadableStreamDefaultReader<Uint8Array> | undefined
    try {
      const path = `/api/reviews/${id}/chat/stream?question=${encodeURIComponent(q)}`
      const res = await api.stream(path, controller.signal)
      if (!res.ok || !res.body || !res.headers.get("content-type")?.startsWith("text/event-stream")) {
        throw new Error(`Chat request failed (${res.status}).`)
      }
      reader = res.body.getReader()
      const decoder = new TextDecoder()
      let buffer = ""

      while (true) {
        const { value, done } = await reader.read()
        if (done) throw new Error("The chat connection closed before the answer was ready.")
        buffer += decoder.decode(value, { stream: true })
        let separator = /\r?\n\r?\n/.exec(buffer)
        while (separator) {
          const block = buffer.slice(0, separator.index)
          buffer = buffer.slice(separator.index + separator[0].length)
          const { event, data } = parseSseBlock(block)
          if (event === "token") {
            let token = data
            try {
              token = JSON.parse(data) as string
            } catch {
              // fall back to raw data
            }
            append(id, (msgs) => {
              const next = msgs.slice()
              const last = next[next.length - 1]
              if (last && last.role === "assistant") {
                next[next.length - 1] = { ...last, content: last.content + token }
              }
              return next
            })
          } else if (event === "error") throw new Error(data || "Chat could not complete.")
          else if (event === "done") return
          separator = /\r?\n\r?\n/.exec(buffer)
        }
      }
    } catch (err) {
      if (!controller.signal.aborted) {
        setError((err as Error).message)
        append(id, (messages) => messages.slice(0, -2))
        try {
          const messages = await api.get<Message[]>(`/api/reviews/${id}/messages`, controller.signal)
          if (!controller.signal.aborted) append(id, () => messages)
        } catch {
          // Keep the previous thread available if the history could not be fetched.
        }
      }
    } finally {
      void reader?.cancel().catch(() => undefined)
      setStreaming(false)
      abortRef.current = null
    }
  }

  return (
    <div className="rise mx-auto flex h-[calc(100dvh-11rem)] min-h-[28rem] max-w-3xl flex-col">
      <div ref={scrollRef} className="min-h-0 flex-1 overflow-y-auto pr-1">
        {!selected && thread.length === 0 && (
          <div className="flex h-full flex-col items-start justify-center">
            <p className="micro-label mb-3">Chat</p>
            <h1 className="display-title">Pick a review to begin.</h1>
            <p className="mt-4 max-w-md text-[13.5px] text-muted-foreground">
              Open a pull request's review and ask anything about its diff — why
              a change was made, where a bug might live, what to test.
            </p>
          </div>
        )}

        {selected && !historyLoaded && !currentHistoryError && (
          <p className="mt-16 text-center text-[13px] text-muted-foreground" role="status">
            Loading conversation…
          </p>
        )}
        {selected && currentHistoryError && (
          <div className="mt-16 text-center text-[13px]">
            <p className="text-signal">{currentHistoryError}</p>
            <Button
              type="button"
              variant="outline"
              className="mt-3"
              onClick={() => {
                setHistoryError(null)
                setHistoryAttempt((attempt) => attempt + 1)
              }}
            >
              Retry loading conversation
            </Button>
          </div>
        )}
        {selected && historyLoaded && thread.length === 0 && (
          <p className="mt-16 text-center text-[13px] text-muted-foreground">
            Ask the first question below.
          </p>
        )}

        {thread.length > 0 && (
          <ul className="divide-y">
            {thread.map((m, i) => {
              const empty = !m.content
              const last = i === thread.length - 1
              return (
                <li key={i} className="rise py-5 first:pt-2">
                  <p className="micro-label mb-2">
                    {m.role === "user" ? "you" : "reviewer"}
                  </p>
                  {empty && m.role === "assistant" && streaming && last ? (
                    <span className="inline-flex items-center gap-2 text-[13px] text-muted-foreground">
                      <Loader2 className="size-3 animate-spin" /> thinking…
                    </span>
                  ) : m.role === "assistant" ? (
                    <div className="w-full text-[14px] leading-relaxed wrap-break-word text-foreground">
                      <ReactMarkdown components={mdComponents}>{m.content}</ReactMarkdown>
                    </div>
                  ) : (
                    <p className="w-full text-[14px] leading-relaxed wrap-break-word whitespace-pre-wrap text-muted-foreground">
                      {m.content}
                    </p>
                  )}
                </li>
              )
            })}
          </ul>
        )}
      </div>

      {error && <p className="mt-2 text-[12.5px] text-signal">{error}</p>}

      <form onSubmit={send} className="mt-4 space-y-2">
        {selected && (
          <div className="flex items-center justify-between gap-2 px-1">
            <span className="stamp truncate">
              {selected.repositoryFullName} · #{selected.prNumber}
              {selected.prTitle ? ` — ${selected.prTitle}` : ""}
            </span>
            <button
              type="button"
              onClick={() => setSelectedId(null)}
              className="text-muted-foreground hover:text-foreground"
              aria-label="Clear selected review"
            >
              <X className="size-3.5" />
            </button>
          </div>
        )}

        <div ref={pickerRef} className="relative">
          {pickerOpen && (
            <div
              role="listbox"
              className="rise absolute right-0 bottom-[calc(100%+0.5rem)] left-0 z-20 overflow-hidden rounded-md border bg-popover shadow-md"
            >
              <div className="border-b px-2 py-2">
                <div className="relative">
                  <Search className="absolute top-1/2 left-2.5 size-3.5 -translate-y-1/2 text-muted-foreground" />
                  <Input
                    ref={searchRef}
                    value={search}
                    onChange={(e) => setSearch(e.target.value)}
                    placeholder="Search by repo, title, or #number…"
                    className="h-8 pl-8 text-[13px]"
                  />
                </div>
              </div>
              <div className="max-h-72 overflow-y-auto">
                {reviewsError && (
                  <p className="px-4 py-6 text-[13px] text-signal">{reviewsError}</p>
                )}
                {!reviews && !reviewsError && (
                  <div className="space-y-px p-2">
                    {Array.from({ length: 4 }).map((_, i) => (
                      <Skeleton key={i} className="h-12 rounded-sm" />
                    ))}
                  </div>
                )}
                {filteredReviews && filteredReviews.length === 0 && (
                  <p className="px-4 py-8 text-center text-[13px] text-muted-foreground">
                    {search ? `No reviews match “${search}”.` : "No reviews yet."}
                  </p>
                )}
                {filteredReviews && filteredReviews.length > 0 && (
                  <ul className="divide-y">
                    {filteredReviews.map((r) => {
                      const active = r.id === selectedId
                      return (
                        <li key={r.id}>
                          <button
                            type="button"
                            onClick={() => pickReview(r.id)}
                            className={cn(
                              "block w-full px-3 py-2.5 text-left transition-colors",
                              active ? "bg-secondary" : "hover:bg-secondary/50"
                            )}
                          >
                            <div className="flex items-center justify-between gap-3">
                              <span className="stamp truncate">
                                {r.repositoryFullName} · #{r.prNumber}
                              </span>
                              <StatusBadge status={r.status} />
                            </div>
                            <p className="mt-0.5 truncate text-[13px]">
                              {r.prTitle || "Untitled pull request"}
                            </p>
                          </button>
                        </li>
                      )
                    })}
                  </ul>
                )}
              </div>
            </div>
          )}

          <div className="flex items-center gap-1 rounded-md border bg-card pr-1 pl-1 focus-within:ring-1 focus-within:ring-ring">
            <Button
              type="button"
              variant="ghost"
              size="icon"
              onClick={() => setPickerOpen((v) => !v)}
              className={cn(
                "size-8 shrink-0 rounded-full text-muted-foreground hover:text-foreground",
                pickerOpen && "bg-secondary text-foreground"
              )}
              aria-label="Choose a review"
              aria-expanded={pickerOpen}
            >
              <Plus className="size-4" />
            </Button>
            <input
              value={question}
              onChange={(e) => setQuestion(e.target.value)}
              placeholder={
                selected ? "Ask about this pull request…" : "Select a review to ask a question"
              }
              disabled={!selected || !historyLoaded || streaming}
              className="h-10 flex-1 bg-transparent px-1 text-[13.5px] outline-none placeholder:text-muted-foreground/60 disabled:cursor-not-allowed"
            />
            <Button
              type="submit"
              size="icon"
              disabled={!selected || !historyLoaded || !question.trim() || streaming}
              className="size-8 shrink-0 rounded-full"
              aria-label="Send"
            >
              {streaming ? (
                <Loader2 className="size-3.5 animate-spin" />
              ) : (
                <ArrowUp className="size-3.5" />
              )}
            </Button>
          </div>
        </div>
      </form>
    </div>
  )
}

const mdComponents = {
  p: (p: React.HTMLAttributes<HTMLParagraphElement>) => (
    <p {...p} className="mb-3 last:mb-0 whitespace-pre-wrap" />
  ),
  a: (p: React.AnchorHTMLAttributes<HTMLAnchorElement>) => (
    <a {...p} target="_blank" rel="noreferrer" className="underline underline-offset-2 hover:text-foreground" />
  ),
  ul: (p: React.HTMLAttributes<HTMLUListElement>) => (
    <ul {...p} className="mb-3 list-disc space-y-1 pl-5 last:mb-0" />
  ),
  ol: (p: React.OlHTMLAttributes<HTMLOListElement>) => (
    <ol {...p} className="mb-3 list-decimal space-y-1 pl-5 last:mb-0" />
  ),
  h1: (p: React.HTMLAttributes<HTMLHeadingElement>) => (
    <h1 {...p} className="mt-2 mb-2 text-[15.5px] font-semibold" />
  ),
  h2: (p: React.HTMLAttributes<HTMLHeadingElement>) => (
    <h2 {...p} className="mt-2 mb-2 text-[15px] font-semibold" />
  ),
  h3: (p: React.HTMLAttributes<HTMLHeadingElement>) => (
    <h3 {...p} className="mt-2 mb-2 text-[14.5px] font-semibold" />
  ),
  blockquote: (p: React.HTMLAttributes<HTMLQuoteElement>) => (
    <blockquote {...p} className="mb-3 border-l-2 border-border pl-3 text-muted-foreground last:mb-0" />
  ),
  code: ({ className, children, ...rest }: React.HTMLAttributes<HTMLElement>) => {
    const inline = !className?.includes("language-")
    return inline ? (
      <code {...rest} className="rounded bg-secondary px-1 py-0.5 font-mono text-[12.5px]">
        {children}
      </code>
    ) : (
      <code {...rest} className={cn("font-mono text-[12.5px]", className)}>
        {children}
      </code>
    )
  },
  pre: (p: React.HTMLAttributes<HTMLPreElement>) => (
    <pre {...p} className="mb-3 overflow-x-auto rounded-md border bg-secondary p-3 last:mb-0" />
  ),
  hr: (p: React.HTMLAttributes<HTMLHRElement>) => (
    <hr {...p} className="my-3 border-border" />
  ),
}

function parseSseBlock(block: string): { event: string; data: string } {
  let event = "message"
  const dataLines: string[] = []
  for (const line of block.split(/\r?\n/)) {
    if (line.startsWith("event:")) event = line.slice(6).trim()
    else if (line.startsWith("data:")) dataLines.push(line.slice(5).replace(/^ /, ""))
  }
  return { event, data: dataLines.join("\n") }
}
