"""Standardized legal document preprocessing package for dts-learning-intelligence."""

from .config import DOCUMENT_PRESETS, DocumentSpec
from .flattener import flatten_legal_tree
from .metadata_extractor import extract_chunk_metadata
from .parsers import parse_document_to_tree, parse_docx_to_tree, parse_lines_to_tree, parse_pdf_to_tree

__all__ = [
    "DOCUMENT_PRESETS",
    "DocumentSpec",
    "parse_document_to_tree",
    "parse_docx_to_tree",
    "parse_lines_to_tree",
    "parse_pdf_to_tree",
    "flatten_legal_tree",
    "extract_chunk_metadata",
]
