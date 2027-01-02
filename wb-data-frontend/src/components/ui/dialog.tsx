import * as React from "react"
import * as DialogPrimitive from "@radix-ui/react-dialog"
import { X } from "lucide-react"

import { cn } from "@/lib/utils"

const Dialog = DialogPrimitive.Root
const DialogTrigger = DialogPrimitive.Trigger
const DialogPortal = DialogPrimitive.Portal
const DialogClose = DialogPrimitive.Close

const DialogOverlay = React.forwardRef<
  React.ElementRef<typeof DialogPrimitive.Overlay>,
  React.ComponentPropsWithoutRef<typeof DialogPrimitive.Overlay>
>(({ className, ...props }, ref) => (
  <DialogPrimitive.Overlay
    ref={ref}
    className={cn("dialog-overlay", className)}
    {...props}
  />
))
DialogOverlay.displayName = DialogPrimitive.Overlay.displayName

const NESTED_OVERLAY_SELECTOR =
  '[data-slot="select-content"], [data-slot="combobox-content"], [data-slot="datetime-picker-content"]'

const OPEN_NESTED_OVERLAY_SELECTOR =
  '[data-slot="select-content"]:not([data-closed]):not([data-ending-style]):not([hidden]), [data-slot="combobox-content"]:not([data-closed]):not([data-ending-style]):not([hidden]), [data-slot="datetime-picker-content"]:not([data-closed]):not([data-ending-style]):not([hidden])'

const DialogContent = React.forwardRef<
  React.ElementRef<typeof DialogPrimitive.Content>,
  React.ComponentPropsWithoutRef<typeof DialogPrimitive.Content> & { 
    hideClose?: boolean;
    fullScreen?: boolean;
    drawer?: boolean;
  }
>(({ className, children, hideClose, fullScreen, drawer, ...props }, ref) => (
  <DialogPortal>
    <DialogOverlay />
    <div
      className={cn(
        "dialog-positioner",
        drawer
          ? "dialog-positioner-drawer"
          : fullScreen
            ? "p-0 block"
            : "grid place-items-center p-6"
      )}
    >
      <DialogPrimitive.Content
        ref={ref}
        data-slot="dialog-content"
        className={cn(
          "dialog-content",
          fullScreen && "dialog-content-fullscreen",
          drawer && "dialog-content-drawer",
          className
        )}
        onEscapeKeyDown={(e) => {
          if (document.querySelector(OPEN_NESTED_OVERLAY_SELECTOR)) {
            e.preventDefault()
          }
          props.onEscapeKeyDown?.(e)
        }}
        onPointerDownOutside={(e) => {
          if (e.target instanceof Element && e.target.closest(NESTED_OVERLAY_SELECTOR)) {
            e.preventDefault()
          }
          props.onPointerDownOutside?.(e)
        }}
        onInteractOutside={(e) => {
          if (e.target instanceof Element && e.target.closest(NESTED_OVERLAY_SELECTOR)) {
            e.preventDefault()
          }
          props.onInteractOutside?.(e)
        }}
        onFocusOutside={(e) => {
          if (e.target instanceof Element && e.target.closest(NESTED_OVERLAY_SELECTOR)) {
            e.preventDefault()
          }
          props.onFocusOutside?.(e)
        }}
        {...props}
      >
        {children}
        {!hideClose && (
          <DialogPrimitive.Close
            type="button"
            aria-label="关闭"
            data-slot="dialog-close"
            className="dialog-close-button dialog-close-icon"
          >
            <X size={18} />
            <span className="sr-only">关闭</span>
          </DialogPrimitive.Close>
        )}
      </DialogPrimitive.Content>
    </div>
  </DialogPortal>
))
DialogContent.displayName = DialogPrimitive.Content.displayName

const DialogHeader = ({
  className,
  ...props
}: React.HTMLAttributes<HTMLDivElement>) => (
  <div
    className={cn("dialog-header", className)}
    {...props}
  />
)
DialogHeader.displayName = "DialogHeader"

const DialogTitle = React.forwardRef<
  React.ElementRef<typeof DialogPrimitive.Title>,
  React.ComponentPropsWithoutRef<typeof DialogPrimitive.Title>
>(({ className, ...props }, ref) => (
  <DialogPrimitive.Title
    ref={ref}
    className={cn("dialog-title", className)}
    {...props}
  />
))
DialogTitle.displayName = DialogPrimitive.Title.displayName

const DialogDescription = React.forwardRef<
  React.ElementRef<typeof DialogPrimitive.Description>,
  React.ComponentPropsWithoutRef<typeof DialogPrimitive.Description>
>(({ className, ...props }, ref) => (
  <DialogPrimitive.Description
    ref={ref}
    className={cn("dialog-description", className)}
    {...props}
  />
))
DialogDescription.displayName = DialogPrimitive.Description.displayName

const DialogBody = ({
  className,
  ...props
}: React.HTMLAttributes<HTMLDivElement>) => (
  <div
    data-slot="dialog-body"
    className={cn("dialog-body", className)}
    {...props}
  />
)
DialogBody.displayName = "DialogBody"

const DialogFooter = ({
  className,
  ...props
}: React.HTMLAttributes<HTMLDivElement>) => (
  <div
    className={cn("dialog-footer", className)}
    {...props}
  />
)
DialogFooter.displayName = "DialogFooter"

export {
  Dialog,
  DialogTrigger,
  DialogPortal,
  DialogOverlay,
  DialogClose,
  DialogContent,
  DialogTitle,
  DialogDescription,
  DialogHeader,
  DialogBody,
  DialogFooter,
}
