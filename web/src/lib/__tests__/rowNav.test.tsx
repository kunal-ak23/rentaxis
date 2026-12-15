import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { linkClickThrough, rowNavHandlers, wantsNewTab } from "../rowNav";

/** Client ask 14 Dec 2026: Ctrl/Cmd+click and middle-click on a list row open a new tab. */
describe("rowNav", () => {
    const open = vi.fn();
    let windowOpen: ReturnType<typeof vi.fn>;

    beforeEach(() => {
        windowOpen = vi.fn();
        vi.stubGlobal("open", windowOpen);
        open.mockReset();
    });
    afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

    function Row() {
        return (
            <table><tbody>
                <tr data-testid="row" {...rowNavHandlers("/en/dashboard/leases/l1", open)}>
                    <td><a href="/en/dashboard/leases/l1" data-testid="link" onClick={linkClickThrough(open)}>A-101</a></td>
                    <td data-testid="cell">Jane</td>
                    <td><button type="button" data-testid="action">⋯</button></td>
                </tr>
            </tbody></table>
        );
    }

    it("says which clicks a browser opens in a new tab", () => {
        const base = { ctrlKey: false, metaKey: false, shiftKey: false, button: 0 };
        expect(wantsNewTab(base)).toBe(false);
        expect(wantsNewTab({ ...base, ctrlKey: true })).toBe(true);
        expect(wantsNewTab({ ...base, metaKey: true })).toBe(true);
        expect(wantsNewTab({ ...base, shiftKey: true })).toBe(true);
        expect(wantsNewTab({ ...base, button: 1 })).toBe(true);
    });

    it("opens in place on a plain click anywhere on the row", () => {
        render(<Row />);
        fireEvent.click(screen.getByTestId("cell"));
        expect(open).toHaveBeenCalledTimes(1);
        expect(windowOpen).not.toHaveBeenCalled();
    });

    it("opens a new tab on Ctrl, Cmd and Shift-click, and on a middle click", () => {
        render(<Row />);
        fireEvent.click(screen.getByTestId("cell"), { ctrlKey: true });
        fireEvent.click(screen.getByTestId("cell"), { metaKey: true });
        fireEvent.click(screen.getByTestId("cell"), { shiftKey: true });
        fireEvent(screen.getByTestId("cell"), new MouseEvent("auxclick", { bubbles: true, cancelable: true, button: 1 }));
        expect(windowOpen).toHaveBeenCalledTimes(4);
        expect(windowOpen).toHaveBeenCalledWith("/en/dashboard/leases/l1", "_blank", "noopener");
        expect(open).not.toHaveBeenCalled();
    });

    it("stops a middle press from starting auto-scroll, which swallows the click on Windows", () => {
        render(<Row />);
        const ev = new MouseEvent("mousedown", { bubbles: true, cancelable: true, button: 1 });
        fireEvent(screen.getByTestId("cell"), ev);
        expect(ev.defaultPrevented).toBe(true);
        const left = new MouseEvent("mousedown", { bubbles: true, cancelable: true, button: 0 });
        fireEvent(screen.getByTestId("cell"), left);
        expect(left.defaultPrevented).toBe(false);
    });

    it("leaves the row's real link to the browser on a modifier or middle click", () => {
        render(<Row />);
        const ctrl = new MouseEvent("click", { bubbles: true, cancelable: true, ctrlKey: true });
        fireEvent(screen.getByTestId("link"), ctrl);
        expect(ctrl.defaultPrevented).toBe(false);
        const middleDown = new MouseEvent("mousedown", { bubbles: true, cancelable: true, button: 1 });
        fireEvent(screen.getByTestId("link"), middleDown);
        expect(middleDown.defaultPrevented).toBe(false);
        fireEvent(screen.getByTestId("link"), new MouseEvent("auxclick", { bubbles: true, cancelable: true, button: 1 }));
        expect(windowOpen).not.toHaveBeenCalled();
        expect(open).not.toHaveBeenCalled();
    });

    it("opens in place, once, on a plain click on the link", () => {
        render(<Row />);
        const plain = new MouseEvent("click", { bubbles: true, cancelable: true });
        fireEvent(screen.getByTestId("link"), plain);
        expect(plain.defaultPrevented).toBe(true);
        expect(open).toHaveBeenCalledTimes(1);
    });

    it("does nothing for a click on a button inside the row", () => {
        render(<Row />);
        fireEvent.click(screen.getByTestId("action"));
        expect(open).not.toHaveBeenCalled();
        expect(windowOpen).not.toHaveBeenCalled();
    });
});
